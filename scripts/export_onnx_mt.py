#!/usr/bin/env python
"""把 Marian(OPUS-MT) / NLLB 导出为 ONNX（encoder + 无 KV-cache 的 decoder），并做 int8 动态量化。

用于 Android 端 ONNX Runtime Mobile 推理（CTranslate2 没有 Android 支持）。

用法：
    python scripts/export_onnx_mt.py --model-dir models/opus-mt-fr-en --kind marian --out models/onnx/opus-fr-en
    python scripts/export_onnx_mt.py --model-dir models/opus-mt-en-zh --kind marian --out models/onnx/opus-en-zh
    python scripts/export_onnx_mt.py --model-dir models/nllb-600m-fp32 --kind nllb  --out models/onnx/nllb-600m
"""
from __future__ import annotations

import argparse
import os
import time

import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from transformers import AutoModelForSeq2SeqLM, AutoTokenizer


class EncoderWrap(torch.nn.Module):
    def __init__(self, model) -> None:
        super().__init__()
        self.encoder = model.get_encoder()

    def forward(self, input_ids, attention_mask):
        return self.encoder(input_ids=input_ids, attention_mask=attention_mask).last_hidden_state


class DecoderWrap(torch.nn.Module):
    """无 KV-cache 的完整 decoder：每次喂入完整已生成序列，输出全序列 logits。

    短句场景（<=64 token）比带 cache 的版本慢 2-3 倍，但实现简单、ONNX 图稳定，
    手机端不必管理 past_key_values 的 24 个张量。
    """

    def __init__(self, model) -> None:
        super().__init__()
        self.decoder = model.get_decoder()
        self.lm_head = model.lm_head
        bias = getattr(model, "final_logits_bias", None)
        self.bias = bias

    def forward(self, decoder_input_ids, encoder_hidden_states, encoder_attention_mask):
        out = self.decoder(
            input_ids=decoder_input_ids,
            encoder_hidden_states=encoder_hidden_states,
            encoder_attention_mask=encoder_attention_mask,
            use_cache=False,
        )
        logits = self.lm_head(out.last_hidden_state)
        # M2M100 / NLLB 的 lm_head 之后还要加 final_logits_bias（Marian 里它恒为 0）
        if self.bias is not None:
            logits = logits + self.bias
        return logits


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-dir", required=True)
    ap.add_argument("--kind", choices=["marian", "nllb"], default="marian")
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-len", type=int, default=96)
    ap.add_argument("--no-quant", action="store_true")
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    print(f"[1] 加载 {args.model_dir} ...")
    t0 = time.time()
    tok = AutoTokenizer.from_pretrained(args.model_dir)
    model = AutoModelForSeq2SeqLM.from_pretrained(args.model_dir, torch_dtype=torch.float32)
    model.eval()
    print(f"    ok {time.time() - t0:.1f}s  params={sum(p.numel() for p in model.parameters()) / 1e6:.1f}M")
    tok.save_pretrained(args.out)

    enc = EncoderWrap(model).eval()
    dec = DecoderWrap(model).eval()

    sample = "Bonjour, ceci est un test de traduction."
    if args.kind == "nllb":
        tok.src_lang = "fra_Latn"
    batch = tok(sample, return_tensors="pt", padding=True, truncation=True, max_length=args.max_len)
    input_ids = batch["input_ids"]
    attn = batch["attention_mask"]
    L = input_ids.shape[1]

    with torch.no_grad():
        hidden = enc(input_ids, attn)
    hidden = hidden.detach()
    dec_ids = torch.ones((1, 2), dtype=torch.long) * (model.config.decoder_start_token_id or 2)

    enc_path = os.path.join(args.out, "encoder.onnx")
    dec_path = os.path.join(args.out, "decoder.onnx")

    print("[2] 导出 encoder ...")
    t0 = time.time()
    torch.onnx.export(
        enc, (input_ids, attn), enc_path,
        input_names=["input_ids", "attention_mask"],
        output_names=["encoder_hidden_states"],
        dynamic_axes={
            "input_ids": {0: "batch", 1: "src_len"},
            "attention_mask": {0: "batch", 1: "src_len"},
            "encoder_hidden_states": {0: "batch", 1: "src_len"},
        },
        opset_version=17,
        dynamo=False,
    )
    print(f"    ok {time.time() - t0:.1f}s")

    print("[3] 导出 decoder ...")
    t0 = time.time()
    torch.onnx.export(
        dec, (dec_ids, hidden, attn), dec_path,
        input_names=["decoder_input_ids", "encoder_hidden_states", "encoder_attention_mask"],
        output_names=["logits"],
        dynamic_axes={
            "decoder_input_ids": {0: "batch", 1: "tgt_len"},
            "encoder_hidden_states": {0: "batch", 1: "src_len"},
            "encoder_attention_mask": {0: "batch", 1: "src_len"},
            "logits": {0: "batch", 1: "tgt_len"},
        },
        opset_version=17,
        dynamo=False,
    )
    print(f"    ok {time.time() - t0:.1f}s")

    if not args.no_quant:
        print("[4] int8 动态量化 ...")
        for p in (enc_path, dec_path):
            q = p.replace(".onnx", ".int8.onnx")
            t0 = time.time()
            quantize_dynamic(p, q, weight_type=QuantType.QInt8)
            print(f"    {os.path.basename(q)}  {os.path.getsize(q) / 1048576:.1f} MB  ({time.time() - t0:.1f}s)")

    for n in sorted(os.listdir(args.out)):
        full = os.path.join(args.out, n)
        if os.path.isfile(full):
            print(f"    {n:28s} {os.path.getsize(full) / 1048576:8.1f} MB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

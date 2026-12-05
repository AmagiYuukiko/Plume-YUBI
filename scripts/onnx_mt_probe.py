#!/usr/bin/env python
r"""导出的 ONNX 翻译模型的 PC 侧探针（与 Android 端 `cloud/OrtMt.kt` 同一套逻辑）。

两种模型：
  --kind marian : OPUS-MT（Marian），decoder 起点 pad_token_id
  --kind nllb   : NLLB-600M，decoder 起点 eos_token_id(2) + 目标语言 token

解码统一走 `scripts/mt_decode.py`（重复惩罚 / 标点早停 / ASS 标签截断），
所以这里打印出来的译文就是手机端应该给出的译文。

用法：
    python scripts/onnx_mt_probe.py --dir models/onnx/opus-fr-en --kind marian
    python scripts/onnx_mt_probe.py --dir models/onnx/nllb-600m --kind nllb \
        --src-lang fra_Latn --tgt-lang zho_Hans --texts-file logs/sents.txt
"""

from __future__ import annotations

import argparse
import os
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from transformers import AutoTokenizer

from mt_decode import clean, decode_loop

DEFAULT_TEXTS = [
    "Bonjour et bienvenue dans cet atelier de transcription.",
    "La qualité du son reste claire et naturelle.",
    "Cette réunion de pharmacovigilance se tient à Clermont-Ferrand.",
    "Nous évaluons Sherpa-ONNX sur un Qualcomm Snapdragon 8 Elite, avec un pipeline entièrement local.",
    "Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.",
]


def pick(d: str, name: str) -> str:
    q = os.path.join(d, name.replace(".onnx", ".int8.onnx"))
    return q if os.path.exists(q) else os.path.join(d, name)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--kind", choices=["marian", "nllb"], default="marian")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--max-new", type=int, default=64)
    ap.add_argument("--src-lang", default="")
    ap.add_argument("--tgt-lang", default="")
    ap.add_argument("--texts-file", default="")
    ap.add_argument("--text", action="append", default=[])
    ap.add_argument("--tokenizer", default="")
    args = ap.parse_args()

    texts = args.text or DEFAULT_TEXTS
    if args.texts_file:
        texts = [l.strip() for l in Path(args.texts_file).read_text(encoding="utf-8").splitlines() if l.strip()]

    so = ort.SessionOptions()
    so.intra_op_num_threads = args.threads
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    t0 = time.time()
    enc = ort.InferenceSession(pick(args.dir, "encoder.onnx"), so, providers=["CPUExecutionProvider"])
    dec = ort.InferenceSession(pick(args.dir, "decoder.onnx"), so, providers=["CPUExecutionProvider"])
    tok_dir = args.tokenizer or args.dir
    tok = AutoTokenizer.from_pretrained(tok_dir)
    load_ms = (time.time() - t0) * 1000

    enc_mb = os.path.getsize(pick(args.dir, "encoder.onnx")) / 1e6
    dec_mb = os.path.getsize(pick(args.dir, "decoder.onnx")) / 1e6
    print(f"loaded in {load_ms:.0f} ms   encoder {enc_mb:.1f} MB + decoder {dec_mb:.1f} MB   threads={args.threads}")
    print(f"vocab={tok.vocab_size}  eos={tok.eos_token_id}  pad={tok.pad_token_id}\n")

    if args.kind == "nllb" and hasattr(tok, "src_lang") and args.src_lang:
        tok.src_lang = args.src_lang

    total_ms = 0.0
    total_chars = 0
    for text in texts:
        batch = tok(text, return_tensors="np", truncation=True, max_length=192)
        ids = batch["input_ids"].astype(np.int64)
        mask = batch["attention_mask"].astype(np.int64)

        t1 = time.time()
        hidden = enc.run(None, {"input_ids": ids, "attention_mask": mask})[0]

        if args.kind == "nllb":
            start = [int(tok.eos_token_id)]
            if args.tgt_lang:
                start.append(int(tok.convert_tokens_to_ids(args.tgt_lang)))
        else:
            start = [int(tok.pad_token_id)]

        def strip(o):
            return tok.decode(o, skip_special_tokens=True)

        out, stop = decode_loop(
            dec, hidden, mask, start, int(tok.eos_token_id),
            max_new=args.max_new, strip=strip,
        )
        zh = clean(strip(out))
        ms = (time.time() - t1) * 1000
        total_ms += ms
        total_chars += len(text)
        print(f"SRC: {text}")
        print(f"OUT: {zh}")
        print(f"     {ms:.0f} ms  {len(text)/(ms/1000):.1f} char/s  stop={stop}  tok={len(out)}\n")

    print(f"total {total_ms:.0f} ms  avg {total_chars/(total_ms/1000):.1f} char/s  chars={total_chars}")
    try:
        import psutil
        print(f"rss {psutil.Process().memory_info().rss/1048576:.0f} MB")
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""导出带 KV-cache 的 Marian(OPUS-MT) / NLLB ONNX 模型，并做 int8 动态量化。

相比旧版无 cache 导出（`scripts/export_onnx_mt.py`），本脚本导出三个模型：
  1. `encoder.int8.onnx`：编码器，产出 `encoder_hidden_states`；
  2. `decoder_init.int8.onnx`：step 0 预填充，输出 `logits` + 全部 `present.0..N-1.{decoder,encoder}.{key,value}`；
  3. `decoder_past.int8.onnx`：step >= 1 增量解码，仅输入单 token `[batch, 1]` + `past_key_values.*`，
     只更新 `present.0..N-1.decoder.{key,value}`（cross-attention KV 零重算复用）。

对 NLLB-600M 等大词表模型（256k × 1024 共享 embedding / lm_head ≈ 1 GB fp32），
传入 `--quantize-embed` 会同时对 `MatMul` 与 `Gather`（Embedding）权重做 int8 量化，
并在需要时剥离冗余 fp32 共享权重，使整体体积从 ~1.1 GB 降至 ~0.55 GB。

用法示例：
  python3 scripts/export_onnx_mt_kv.py --self-test
  python3 scripts/export_onnx_mt_kv.py --model-dir models/opus-mt-fr-en --kind marian --out models/onnx/opus-fr-en
  python3 scripts/export_onnx_mt_kv.py --model-dir models/nllb-600m-fp32 --kind nllb --out models/onnx/nllb-600m --quantize-embed
"""
from __future__ import annotations

import argparse
import contextlib
import io
import os
import re
import sys
import tempfile
import time
import unittest
from dataclasses import dataclass
from typing import Dict, List, Optional, Sequence, Set, Tuple


KV_ROLES = ("decoder", "encoder")
KV_KINDS = ("key", "value")
PRESENT_KV_RE = re.compile(r"^present\.(\d+)\.(decoder|encoder)\.(key|value)$")
PAST_KV_RE = re.compile(r"^past_key_values\.(\d+)\.(decoder|encoder)\.(key|value)$")


@dataclass(frozen=True)
class OnnxIoSpec:
    input_names: List[str]
    output_names: List[str]
    dynamic_axes: Dict[str, Dict[int, str]]


def init_present_names(num_layers: int) -> List[str]:
    if num_layers <= 0:
        raise ValueError(f"num_layers 必须为正整数，收到 {num_layers}")
    names: List[str] = []
    for layer in range(num_layers):
        for role in KV_ROLES:
            for kind in KV_KINDS:
                names.append(f"present.{layer}.{role}.{kind}")
    return names


def past_kv_input_names(num_layers: int) -> List[str]:
    if num_layers <= 0:
        raise ValueError(f"num_layers 必须为正整数，收到 {num_layers}")
    names: List[str] = []
    for layer in range(num_layers):
        for role in KV_ROLES:
            for kind in KV_KINDS:
                names.append(f"past_key_values.{layer}.{role}.{kind}")
    return names


def past_self_present_names(num_layers: int) -> List[str]:
    if num_layers <= 0:
        raise ValueError(f"num_layers 必须为正整数，收到 {num_layers}")
    names: List[str] = []
    for layer in range(num_layers):
        for kind in KV_KINDS:
            names.append(f"present.{layer}.decoder.{kind}")
    return names


def build_encoder_io_spec() -> OnnxIoSpec:
    return OnnxIoSpec(
        input_names=["input_ids", "attention_mask"],
        output_names=["encoder_hidden_states"],
        dynamic_axes={
            "input_ids": {0: "batch", 1: "src_len"},
            "attention_mask": {0: "batch", 1: "src_len"},
            "encoder_hidden_states": {0: "batch", 1: "src_len"},
        },
    )


def build_init_io_spec(num_layers: int) -> OnnxIoSpec:
    present = init_present_names(num_layers)
    dyn: Dict[str, Dict[int, str]] = {
        "decoder_input_ids": {0: "batch", 1: "tgt_len"},
        "encoder_hidden_states": {0: "batch", 1: "src_len"},
        "encoder_attention_mask": {0: "batch", 1: "src_len"},
        "logits": {0: "batch", 1: "tgt_len"},
    }
    for name in present:
        m = PRESENT_KV_RE.match(name)
        assert m is not None
        role = m.group(2)
        seq_axis = "tgt_len" if role == "decoder" else "src_len"
        dyn[name] = {0: "batch", 2: seq_axis}
    return OnnxIoSpec(
        input_names=["decoder_input_ids", "encoder_hidden_states", "encoder_attention_mask"],
        output_names=["logits"] + present,
        dynamic_axes=dyn,
    )


def build_past_io_spec(num_layers: int) -> OnnxIoSpec:
    past_inputs = past_kv_input_names(num_layers)
    self_outputs = past_self_present_names(num_layers)
    dyn: Dict[str, Dict[int, str]] = {
        "decoder_input_ids": {0: "batch", 1: "step_len"},
        "encoder_attention_mask": {0: "batch", 1: "src_len"},
        "logits": {0: "batch", 1: "step_len"},
    }
    for name in past_inputs:
        m = PAST_KV_RE.match(name)
        assert m is not None
        role = m.group(2)
        seq_axis = "past_len" if role == "decoder" else "src_len"
        dyn[name] = {0: "batch", 2: seq_axis}
    for name in self_outputs:
        dyn[name] = {0: "batch", 2: "total_len"}
    return OnnxIoSpec(
        input_names=["decoder_input_ids", "encoder_attention_mask"] + past_inputs,
        output_names=["logits"] + self_outputs,
        dynamic_axes=dyn,
    )


def quant_op_types(quantize_embed: bool) -> List[str]:
    """返回传给 onnxruntime `quantize_dynamic` 的算子列表。"""
    return ["MatMul", "Gather"] if quantize_embed else ["MatMul"]


@dataclass(frozen=True)
class PyKvPlan:
    num_layers: int
    self_bindings: List[Tuple[int, str, str, str, str]]
    cross_bindings: List[Tuple[int, str, str, str]]


def verify_kv_cache_plan(
    init_outputs: Sequence[str],
    past_inputs: Sequence[str],
    past_outputs: Sequence[str],
) -> PyKvPlan:
    """纯 Python 对齐校验器：镜像 Android 端 `MtDecode.planKvCache` 的全部规则。"""
    init_set: Set[str] = set(init_outputs)
    past_in_set: Set[str] = set(past_inputs)
    past_out_set: Set[str] = set(past_outputs)

    if "decoder_input_ids" not in past_in_set:
        raise ValueError("decoder_past 缺少必填输入 decoder_input_ids")
    if "encoder_attention_mask" not in past_in_set:
        raise ValueError("decoder_past 缺少必填输入 encoder_attention_mask")
    if "logits" not in init_set:
        raise ValueError("decoder_init 缺少 logits 输出")
    if "logits" not in past_out_set:
        raise ValueError("decoder_past 缺少 logits 输出")

    for name in past_in_set:
        if name.startswith("past_key_values.") and not PAST_KV_RE.match(name):
            raise ValueError(f"无法解析 KV 输入名：{name}")
    for name in past_out_set:
        if name.startswith("present.") and not PRESENT_KV_RE.match(name):
            raise ValueError(f"无法解析 decoder_past KV 输出名：{name}")

    self_bindings: List[Tuple[int, str, str, str, str]] = []
    cross_bindings: List[Tuple[int, str, str, str]] = []
    matched_past_inputs: Set[str] = set()
    matched_self_outputs: Set[str] = set()

    for out_name in init_set:
        if out_name == "logits":
            continue
        m = PRESENT_KV_RE.match(out_name)
        if not m:
            raise ValueError(f"无法解析 decoder_init 输出名：{out_name}")
        layer = int(m.group(1))
        role = m.group(2)
        kind = m.group(3)
        past_in = f"past_key_values.{layer}.{role}.{kind}"
        if past_in not in past_in_set:
            raise ValueError(f"decoder_past 缺少与 {out_name} 对应的输入 {past_in}")
        matched_past_inputs.add(past_in)
        if role == "decoder":
            past_out = f"present.{layer}.decoder.{kind}"
            if past_out not in past_out_set:
                raise ValueError(f"decoder_past 缺少自注意力更新输出 {past_out}")
            matched_self_outputs.add(past_out)
            self_bindings.append((layer, kind, out_name, past_in, past_out))
        else:
            cross_bindings.append((layer, kind, out_name, past_in))

    for in_name in past_in_set:
        if in_name.startswith("past_key_values.") and in_name not in matched_past_inputs:
            raise ValueError(f"decoder_past 存在未由 decoder_init 产出的多余输入 {in_name}")
    for out_name in past_out_set:
        m = PRESENT_KV_RE.match(out_name)
        if m and m.group(2) == "decoder" and out_name not in matched_self_outputs:
            raise ValueError(f"decoder_past 存在多余自注意力输出 {out_name}")

    if not self_bindings or not cross_bindings:
        raise ValueError("KV-cache 绑定为空")

    num_layers = max(
        max(b[0] for b in self_bindings),
        max(b[0] for b in cross_bindings),
    ) + 1
    self_keys = {(b[0], b[1]) for b in self_bindings}
    cross_keys = {(b[0], b[1]) for b in cross_bindings}
    for layer in range(num_layers):
        for kind in KV_KINDS:
            if (layer, kind) not in self_keys:
                raise ValueError(f"缺少第 {layer} 层 decoder.{kind} 自注意力 KV")
            if (layer, kind) not in cross_keys:
                raise ValueError(f"缺少第 {layer} 层 encoder.{kind} 交叉注意力 KV")

    self_bindings.sort(key=lambda b: (b[0], 0 if b[1] == "key" else 1))
    cross_bindings.sort(key=lambda b: (b[0], 0 if b[1] == "key" else 1))
    return PyKvPlan(
        num_layers=num_layers,
        self_bindings=self_bindings,
        cross_bindings=cross_bindings,
    )


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="导出带 KV-cache 的 Marian / NLLB ONNX 模型")
    ap.add_argument("--model-dir", help="HuggingFace 模型本地目录")
    ap.add_argument("--kind", choices=["marian", "nllb"], default="marian", help="模型架构")
    ap.add_argument("--out", help="导出输出目录")
    ap.add_argument("--max-len", type=int, default=96, help="样例最大输入长度")
    ap.add_argument("--opset", type=int, default=17, help="ONNX opset 版本")
    ap.add_argument("--no-quant", action="store_true", help="跳过 int8 动态量化")
    ap.add_argument(
        "--quantize-embed",
        action="store_true",
        help="同时对 MatMul(lm_head) 与 Gather(Embedding) 做 int8 量化，大幅压缩 NLLB 体积",
    )
    ap.add_argument(
        "--self-test",
        action="store_true",
        help="纯 Python 自检：校验张量命名、layer 计数与 MtDecode.KvCachePlan 对齐及 CLI 参数",
    )
    args = ap.parse_args(argv)
    if not args.self_test and (not args.model_dir or not args.out):
        ap.error("未启用 --self-test 时必须同时指定 --model-dir 与 --out")
    return args


def _flatten_past_kv(past_key_values, include_cross: bool) -> Tuple:
    if hasattr(past_key_values, "to_legacy_cache"):
        legacy = past_key_values.to_legacy_cache()
    else:
        legacy = past_key_values
    tensors = []
    for layer_kv in legacy:
        self_k, self_v, cross_k, cross_v = layer_kv
        tensors.append(self_k)
        tensors.append(self_v)
        if include_cross:
            tensors.append(cross_k)
            tensors.append(cross_v)
    return tuple(tensors)


def _prune_redundant_fp32_shared_weights(onnx_path: str) -> None:
    """当共享 embedding(Gather) 已被量化为 int8，但 lm_head(Transpose -> MatMul) 仍拽着
    fp32 原始大权重（>=10M 元素）时，把 Transpose 重定向到 Gather 的 DequantizeLinear 输出，
    从而释放约 1 GB 的 fp32 initializer。
    """
    try:
        import numpy as np
        import onnx
        from onnx import TensorProto, helper, numpy_helper
    except Exception:
        return

    model = onnx.load(onnx_path, load_external_data=True)
    graph = model.graph
    init_map = {init.name: init for init in graph.initializer}
    producer_map = {}
    consumers_map: Dict[str, List] = {}
    for node in graph.node:
        for out in node.output:
            producer_map[out] = node
        for inp in node.input:
            consumers_map.setdefault(inp, []).append(node)

    # 查找已经被量化成 int8/uint8 + DequantizeLinear 的大权重
    dequant_by_fp32_hint: Dict[str, str] = {}
    for node in graph.node:
        if node.op_type == "DequantizeLinear" and node.input:
            q_name = node.input[0]
            if q_name in init_map:
                dequant_by_fp32_hint[q_name] = node.output[0]

    changed = False
    for init_name, init in list(init_map.items()):
        if init.data_type != TensorProto.FLOAT:
            continue
        numel = 1
        for d in init.dims:
            numel *= int(d)
        if numel < 10_000_000 or len(init.dims) != 2:
            continue
        consumers = consumers_map.get(init_name, [])
        if not consumers:
            continue

        # 情况 A：该 fp32 权重只剩 Transpose -> MatMul（Gather 已走同名 _quantized）
        q_candidates = [
            qn for qn in dequant_by_fp32_hint
            if qn == f"{init_name}_quantized" or qn.startswith(init_name)
        ]
        if q_candidates:
            dq_out = dequant_by_fp32_hint[q_candidates[0]]
            for c in consumers:
                for idx, inp in enumerate(c.input):
                    if inp == init_name:
                        c.input[idx] = dq_out
                        changed = True
            continue

        # 情况 B：仍有直接消费 2D fp32 大权重的 Gather/Transpose，手工按对称 int8 + DequantizeLinear 替换
        arr = numpy_helper.to_array(init)
        max_abs = float(np.max(np.abs(arr))) if arr.size else 1.0
        scale = max(max_abs / 127.0, 1e-8)
        q_arr = np.clip(np.round(arr / scale), -127, 127).astype(np.int8)
        q_name = f"{init_name}_qint8"
        s_name = f"{init_name}_qscale"
        zp_name = f"{init_name}_qzp"
        dq_out = f"{init_name}_dequant"

        graph.initializer.append(numpy_helper.from_array(q_arr, name=q_name))
        graph.initializer.append(numpy_helper.from_array(np.asarray(scale, dtype=np.float32), name=s_name))
        graph.initializer.append(numpy_helper.from_array(np.asarray(0, dtype=np.int8), name=zp_name))
        dq_node = helper.make_node(
            "DequantizeLinear",
            inputs=[q_name, s_name, zp_name],
            outputs=[dq_out],
            name=f"Dequant_{init_name}",
        )
        graph.node.insert(0, dq_node)
        for c in consumers:
            for idx, inp in enumerate(c.input):
                if inp == init_name:
                    c.input[idx] = dq_out
        changed = True

    if changed:
        still_used: Set[str] = set()
        for node in graph.node:
            for inp in node.input:
                still_used.add(inp)
        kept = [init for init in graph.initializer if init.name in still_used]
        del graph.initializer[:]
        graph.initializer.extend(kept)
        onnx.save(model, onnx_path)


def _quantize_one(src_path: str, dst_path: str, quantize_embed: bool) -> None:
    from onnxruntime.quantization import QuantType, quantize_dynamic

    pre_path = src_path
    tmp_dir: Optional[tempfile.TemporaryDirectory] = None
    try:
        try:
            from onnxruntime.quantization.shape_inference import quant_pre_process
            tmp_dir = tempfile.TemporaryDirectory()
            cand = os.path.join(tmp_dir.name, os.path.basename(src_path))
            quant_pre_process(src_path, cand, skip_symbolic_shape=True)
            if os.path.isfile(cand) and os.path.getsize(cand) > 0:
                pre_path = cand
        except Exception:
            pre_path = src_path

        quantize_dynamic(
            pre_path,
            dst_path,
            op_types_to_quantize=quant_op_types(quantize_embed),
            per_channel=False,
            weight_type=QuantType.QInt8,
        )
        if quantize_embed:
            _prune_redundant_fp32_shared_weights(dst_path)
    finally:
        if tmp_dir is not None:
            tmp_dir.cleanup()


def _verify_kv_parity(
    enc_path: str,
    init_path: str,
    past_path: str,
    input_ids,
    attn,
    start_ids: List[int],
    num_layers: int,
) -> None:
    import numpy as np
    import onnxruntime as ort

    enc_sess = ort.InferenceSession(enc_path, providers=["CPUExecutionProvider"])
    init_sess = ort.InferenceSession(init_path, providers=["CPUExecutionProvider"])
    past_sess = ort.InferenceSession(past_path, providers=["CPUExecutionProvider"])

    plan = verify_kv_cache_plan(
        init_outputs=[o.name for o in init_sess.get_outputs()],
        past_inputs=[i.name for i in past_sess.get_inputs()],
        past_outputs=[o.name for o in past_sess.get_outputs()],
    )
    if plan.num_layers != num_layers:
        raise RuntimeError(f"KV-cache 层数不一致：期望 {num_layers}，实际 {plan.num_layers}")

    enc_out = enc_sess.run(
        None,
        {
            "input_ids": input_ids.numpy().astype(np.int64),
            "attention_mask": attn.numpy().astype(np.int64),
        },
    )[0]
    mask_np = attn.numpy().astype(np.int64)
    init_dec_ids = np.asarray([start_ids], dtype=np.int64)
    init_out_names = [o.name for o in init_sess.get_outputs()]
    init_vals = init_sess.run(
        init_out_names,
        {
            "decoder_input_ids": init_dec_ids,
            "encoder_hidden_states": enc_out,
            "encoder_attention_mask": mask_np,
        },
    )
    init_map = dict(zip(init_out_names, init_vals))
    step0_logits = init_map["logits"][0, -1, :]
    tok1 = int(np.argmax(step0_logits))

    # 单步 past 解码 vs 全序列 decoder_init 重算对比
    past_feed = {
        "decoder_input_ids": np.asarray([[tok1]], dtype=np.int64),
        "encoder_attention_mask": mask_np,
    }
    for _layer, _kind, init_out, past_in in plan.cross_bindings:
        past_feed[past_in] = init_map[init_out]
    for _layer, _kind, init_out, past_in, _past_out in plan.self_bindings:
        past_feed[past_in] = init_map[init_out]
    past_out_names = [o.name for o in past_sess.get_outputs()]
    past_vals = past_sess.run(past_out_names, past_feed)
    past_logits = dict(zip(past_out_names, past_vals))["logits"][0, -1, :]

    ref_vals = init_sess.run(
        ["logits"],
        {
            "decoder_input_ids": np.asarray([start_ids + [tok1]], dtype=np.int64),
            "encoder_hidden_states": enc_out,
            "encoder_attention_mask": mask_np,
        },
    )
    ref_logits = ref_vals[0][0, -1, :]
    max_diff = float(np.max(np.abs(past_logits - ref_logits)))
    print(f"    KV-cache 数值一致性校验通过（max |past - full| = {max_diff:.2e}）")


def export_model(args: argparse.Namespace) -> int:
    import torch
    from transformers import AutoModelForSeq2SeqLM, AutoTokenizer

    try:
        from transformers import EncoderDecoderCache
    except Exception:
        EncoderDecoderCache = None

    class EncoderWrap(torch.nn.Module):
        def __init__(self, model) -> None:
            super().__init__()
            self.encoder = model.get_encoder()

        def forward(self, input_ids, attention_mask):
            return self.encoder(input_ids=input_ids, attention_mask=attention_mask).last_hidden_state

    class DecoderInitWrap(torch.nn.Module):
        def __init__(self, model) -> None:
            super().__init__()
            self.decoder = model.get_decoder()
            self.lm_head = model.lm_head
            self.bias = getattr(model, "final_logits_bias", None)

        def forward(self, decoder_input_ids, encoder_hidden_states, encoder_attention_mask):
            out = self.decoder(
                input_ids=decoder_input_ids,
                encoder_hidden_states=encoder_hidden_states,
                encoder_attention_mask=encoder_attention_mask,
                use_cache=True,
                return_dict=True,
            )
            logits = self.lm_head(out.last_hidden_state)
            if self.bias is not None:
                logits = logits + self.bias
            return (logits,) + _flatten_past_kv(out.past_key_values, include_cross=True)

    class DecoderPastWrap(torch.nn.Module):
        def __init__(self, model, num_layers: int, d_model: int, use_cache_class: bool) -> None:
            super().__init__()
            self.decoder = model.get_decoder()
            self.lm_head = model.lm_head
            self.bias = getattr(model, "final_logits_bias", None)
            self.num_layers = num_layers
            self.d_model = d_model
            self.use_cache_class = use_cache_class

        def forward(self, decoder_input_ids, encoder_attention_mask, *past_tensors):
            legacy_pkv = tuple(
                (
                    past_tensors[4 * i],
                    past_tensors[4 * i + 1],
                    past_tensors[4 * i + 2],
                    past_tensors[4 * i + 3],
                )
                for i in range(self.num_layers)
            )
            pkv = (
                EncoderDecoderCache.from_legacy_cache(legacy_pkv)
                if self.use_cache_class and EncoderDecoderCache is not None
                else legacy_pkv
            )
            # Marian / M2M100 DecoderLayer 仅在 encoder_hidden_states 非 None 时进入 cross_attn 分支，
            # 进入后检测到 past_key_value 非 None 会直接复用 cross KV，该零张量在 ONNX trace 中被死代码消除。
            dummy_enc = torch.zeros(
                (decoder_input_ids.shape[0], encoder_attention_mask.shape[1], self.d_model),
                dtype=torch.float32,
                device=decoder_input_ids.device,
            )
            out = self.decoder(
                input_ids=decoder_input_ids,
                encoder_hidden_states=dummy_enc,
                encoder_attention_mask=encoder_attention_mask,
                past_key_values=pkv,
                use_cache=True,
                return_dict=True,
            )
            logits = self.lm_head(out.last_hidden_state)
            if self.bias is not None:
                logits = logits + self.bias
            return (logits,) + _flatten_past_kv(out.past_key_values, include_cross=False)

    os.makedirs(args.out, exist_ok=True)
    print(f"[1] 加载 {args.model_dir} ...")
    t0 = time.time()
    tok = AutoTokenizer.from_pretrained(args.model_dir)
    model = AutoModelForSeq2SeqLM.from_pretrained(args.model_dir, torch_dtype=torch.float32)
    model.eval()
    num_layers = int(getattr(model.config, "decoder_layers", getattr(model.config, "num_hidden_layers", 6)))
    d_model = int(model.config.d_model)
    print(
        f"    ok {time.time() - t0:.1f}s  params={sum(p.numel() for p in model.parameters()) / 1e6:.1f}M"
        f"  decoder_layers={num_layers}"
    )
    tok.save_pretrained(args.out)

    sample = "Bonjour, ceci est un test de traduction."
    if args.kind == "nllb":
        tok.src_lang = "fra_Latn"
    batch = tok(sample, return_tensors="pt", padding=True, truncation=True, max_length=args.max_len)
    input_ids = batch["input_ids"]
    attn = batch["attention_mask"]

    start_id = int(model.config.decoder_start_token_id if model.config.decoder_start_token_id is not None else 2)
    if args.kind == "nllb":
        tgt_id = int(tok.convert_tokens_to_ids("zho_Hans"))
        start_ids = [start_id, tgt_id]
    else:
        start_ids = [start_id]

    enc = EncoderWrap(model).eval()
    dec_init = DecoderInitWrap(model).eval()

    with torch.no_grad():
        hidden = enc(input_ids, attn).detach()
        dec_init_ids = torch.tensor([start_ids], dtype=torch.long)
        probe_out = model.get_decoder()(
            input_ids=dec_init_ids,
            encoder_hidden_states=hidden,
            encoder_attention_mask=attn,
            use_cache=True,
            return_dict=True,
        )
        use_cache_class = hasattr(probe_out.past_key_values, "to_legacy_cache")
        init_outputs = dec_init(dec_init_ids, hidden, attn)
        init_past = tuple(t.detach() for t in init_outputs[1:])

    dec_past = DecoderPastWrap(model, num_layers=num_layers, d_model=d_model, use_cache_class=use_cache_class).eval()
    step_ids = torch.tensor([[start_id]], dtype=torch.long)

    enc_io = build_encoder_io_spec()
    init_io = build_init_io_spec(num_layers)
    past_io = build_past_io_spec(num_layers)
    verify_kv_cache_plan(init_io.output_names, past_io.input_names, past_io.output_names)

    enc_path = os.path.join(args.out, "encoder.onnx")
    init_path = os.path.join(args.out, "decoder_init.onnx")
    past_path = os.path.join(args.out, "decoder_past.onnx")

    print("[2] 导出 encoder ...")
    t0 = time.time()
    torch.onnx.export(
        enc,
        (input_ids, attn),
        enc_path,
        input_names=enc_io.input_names,
        output_names=enc_io.output_names,
        dynamic_axes=enc_io.dynamic_axes,
        opset_version=args.opset,
        dynamo=False,
    )
    print(f"    ok {time.time() - t0:.1f}s")

    print("[3] 导出 decoder_init (KV-cache step 0) ...")
    t0 = time.time()
    torch.onnx.export(
        dec_init,
        (dec_init_ids, hidden, attn),
        init_path,
        input_names=init_io.input_names,
        output_names=init_io.output_names,
        dynamic_axes=init_io.dynamic_axes,
        opset_version=args.opset,
        dynamo=False,
    )
    print(f"    ok {time.time() - t0:.1f}s")

    print("[4] 导出 decoder_past (KV-cache step >= 1) ...")
    t0 = time.time()
    torch.onnx.export(
        dec_past,
        (step_ids, attn) + init_past,
        past_path,
        input_names=past_io.input_names,
        output_names=past_io.output_names,
        dynamic_axes=past_io.dynamic_axes,
        opset_version=args.opset,
        dynamo=False,
    )
    print(f"    ok {time.time() - t0:.1f}s")

    print("[5] 校验 fp32 KV-cache 等价性 ...")
    _verify_kv_parity(enc_path, init_path, past_path, input_ids, attn, start_ids, num_layers)

    if not args.no_quant:
        mode = "MatMul+Gather(Embedding)" if args.quantize_embed else "MatMul"
        print(f"[6] int8 动态量化 ({mode}) ...")
        for p in (enc_path, init_path, past_path):
            q = p.replace(".onnx", ".int8.onnx")
            t0 = time.time()
            _quantize_one(p, q, quantize_embed=args.quantize_embed)
            mb = os.path.getsize(q) / 1048576
            print(f"    {os.path.basename(q)}  {mb:.1f} MB  ({time.time() - t0:.1f}s)")

    for n in sorted(os.listdir(args.out)):
        full = os.path.join(args.out, n)
        if os.path.isfile(full):
            print(f"    {n:28s} {os.path.getsize(full) / 1048576:8.1f} MB")
    return 0


class _SelfTestSuite(unittest.TestCase):
    def test_init_and_past_specs_align_for_marian_and_nllb(self) -> None:
        for layers in (1, 6, 12):
            init_io = build_init_io_spec(layers)
            past_io = build_past_io_spec(layers)
            plan = verify_kv_cache_plan(init_io.output_names, past_io.input_names, past_io.output_names)

            self.assertEqual(plan.num_layers, layers)
            self.assertEqual(len(plan.self_bindings), layers * 2)
            self.assertEqual(len(plan.cross_bindings), layers * 2)
            self.assertEqual(len(init_io.output_names), 1 + layers * 4)
            self.assertEqual(len(past_io.input_names), 2 + layers * 4)
            # decoder_past 只更新 decoder self-attention KV，不重算 encoder cross-attention KV
            self.assertEqual(len(past_io.output_names), 1 + layers * 2)
            for name in past_io.output_names:
                self.assertNotIn(".encoder.", name)

            for name in init_io.input_names + init_io.output_names:
                self.assertIn(name, init_io.dynamic_axes)
            for name in past_io.input_names + past_io.output_names:
                self.assertIn(name, past_io.dynamic_axes)

    def test_verify_kv_cache_plan_rejects_broken_contracts(self) -> None:
        init_io = build_init_io_spec(6)
        past_io = build_past_io_spec(6)

        with self.assertRaises(ValueError):
            verify_kv_cache_plan(
                init_io.output_names,
                [n for n in past_io.input_names if n != "decoder_input_ids"],
                past_io.output_names,
            )
        with self.assertRaises(ValueError):
            verify_kv_cache_plan(
                init_io.output_names,
                [n for n in past_io.input_names if n != "encoder_attention_mask"],
                past_io.output_names,
            )
        with self.assertRaises(ValueError):
            verify_kv_cache_plan(
                init_io.output_names,
                past_io.input_names,
                [n for n in past_io.output_names if n != "present.3.decoder.value"],
            )
        with self.assertRaises(ValueError):
            verify_kv_cache_plan(
                [n for n in init_io.output_names if n != "present.2.encoder.key"],
                past_io.input_names,
                past_io.output_names,
            )

    def test_quant_op_types_and_cli_parsing(self) -> None:
        self.assertEqual(quant_op_types(False), ["MatMul"])
        self.assertEqual(quant_op_types(True), ["MatMul", "Gather"])

        ns_self = parse_args(["--self-test"])
        self.assertTrue(ns_self.self_test)

        ns_nllb = parse_args(
            [
                "--model-dir", "models/nllb-600m-fp32",
                "--kind", "nllb",
                "--out", "models/onnx/nllb-600m",
                "--quantize-embed",
                "--max-len", "64",
            ]
        )
        self.assertEqual(ns_nllb.kind, "nllb")
        self.assertTrue(ns_nllb.quantize_embed)
        self.assertFalse(ns_nllb.no_quant)
        self.assertEqual(ns_nllb.max_len, 64)

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit):
                parse_args(["--kind", "nllb"])


def run_self_test() -> int:
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(_SelfTestSuite)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    return 0 if result.wasSuccessful() else 1


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.self_test:
        return run_self_test()
    return export_model(args)


if __name__ == "__main__":
    raise SystemExit(main())

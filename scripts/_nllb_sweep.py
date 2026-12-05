#!/usr/bin/env python
"""NLLB ONNX 解码参数扫描：重复惩罚 / max_new / 起始 token 对「提前 EOS」的影响。

现象：`Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.`
在无 KV-cache 的导出上只译出前半句就 EOS（而 CTranslate2 带 cache 的版本是完整的）。
这里把可调旋钮扫一遍，看有没有能让长句走完的配置。

用法：python scripts/_nllb_sweep.py
"""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np
import onnxruntime as ort
from transformers import AutoTokenizer

sys.path.insert(0, str(Path(__file__).resolve().parent))
from mt_bans import banned_for  # noqa: E402
from mt_decode import clean, decode_loop  # noqa: E402

D = Path(__file__).resolve().parent.parent / "models" / "onnx" / "nllb-600m"
SENTS = [
    "Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.",
    "Nous testons aujourd'hui la reconnaissance vocale en français, tirement en local, sur le processeur du téléphone.",
]


def main() -> int:
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    enc = ort.InferenceSession(str(D / "encoder.int8.onnx"), so, providers=["CPUExecutionProvider"])
    dec = ort.InferenceSession(str(D / "decoder.int8.onnx"), so, providers=["CPUExecutionProvider"])
    tok = AutoTokenizer.from_pretrained(str(D), src_lang="fra_Latn")
    banned = banned_for(tok)
    tgt = int(tok.convert_tokens_to_ids("zho_Hans"))
    eos = int(tok.eos_token_id)

    for s in SENTS:
        b = tok(s, return_tensors="np", truncation=True, max_length=192)
        ids = b["input_ids"].astype(np.int64)
        mask = b["attention_mask"].astype(np.int64)
        hidden = enc.run(None, {"input_ids": ids, "attention_mask": mask})[0]
        print(f"\nSRC {s}")
        for pen in (1.0, 1.08, 1.15, 1.3):
            for use_banned in (False, True):
                out, stop = decode_loop(
                    dec, hidden, mask, [eos, tgt], eos, max_new=80,
                    repeat_penalty=pen, strip=lambda o: tok.decode(o, skip_special_tokens=True),
                    banned_ids=banned if use_banned else None,
                )
                txt = clean(tok.decode(out, skip_special_tokens=True))
                print(f"  pen={pen:<4} banned={int(use_banned)} stop={stop:<6} n={len(out):<3} {txt}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

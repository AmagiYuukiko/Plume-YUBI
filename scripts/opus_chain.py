#!/usr/bin/env python
"""OPUS-MT 法语→英语→中文 两段级联（ONNX int8），端到端验证译文与速度。

法语没有 opus-mt-fr-zh 直连模型，只能 fr→en→zh 两跳。本脚本把两段串起来，
量出真实链路的耗时与质量，作为 Android 端同一链路的参考基准。

用法：python scripts/opus_chain.py
"""
from __future__ import annotations

import os
import time

import numpy as np
import onnxruntime as ort
from transformers import AutoTokenizer

from mt_decode import clean, decode_loop

ROOT = r"D:\harness installed apps\parakeet-fr-workbench\models\onnx"
FR_EN = os.path.join(ROOT, "opus-fr-en")
EN_ZH = os.path.join(ROOT, "opus-en-zh")

SENTS = [
    "Bonjour et bienvenue dans cet atelier de transcription.",
    "Nous testons aujourd'hui la reconnaissance vocale en français, entièrement en local, sur le processeur du téléphone.",
    "La qualité du son reste claire et naturelle.",
    "Cette réunion de pharmacovigilance se tient à Clermont-Ferrand.",
    "Nous évaluons Sherpa-ONNX sur un Qualcomm Snapdragon 8 Elite, avec un pipeline entièrement local.",
    "Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.",
]


def pick(d: str, name: str) -> str:
    q = os.path.join(d, name.replace(".onnx", ".int8.onnx"))
    return q if os.path.exists(q) else os.path.join(d, name)


def session(d: str, threads: int = 4) -> tuple[ort.InferenceSession, ort.InferenceSession, AutoTokenizer]:
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    enc = ort.InferenceSession(pick(d, "encoder.onnx"), so, providers=["CPUExecutionProvider"])
    dec = ort.InferenceSession(pick(d, "decoder.onnx"), so, providers=["CPUExecutionProvider"])
    tok = AutoTokenizer.from_pretrained(d)
    return enc, dec, tok


def translate(text: str, sess, max_new: int = 96) -> tuple[str, str]:
    enc, dec, tok = sess
    batch = tok(text, return_tensors="np", truncation=True, max_length=192)
    ids = batch["input_ids"].astype(np.int64)
    mask = batch["attention_mask"].astype(np.int64)
    hidden = enc.run(None, {"input_ids": ids, "attention_mask": mask})[0]
    eos = int(tok.eos_token_id)

    def strip(o):
        return tok.decode(o, skip_special_tokens=True)

    # 与 Android 端 OrtMt.runStage 完全相同的三条硬约束
    out, stop = decode_loop(
        dec, hidden, mask, [int(tok.pad_token_id)], eos, max_new=max_new, strip=strip
    )
    return clean(strip(out)), stop


def main() -> int:
    t0 = time.time()
    a = session(FR_EN)
    b = session(EN_ZH)
    print(f"load two stages {(time.time() - t0) * 1000:.0f} ms  (fr-en 47.6+82.9 MB, en-zh 50.3+88.3 MB)\n")

    total_ms = 0.0
    total_chars = 0
    for s in SENTS:
        t0 = time.time()
        en, stop1 = translate(s, a)
        zh, stop2 = translate(en, b)
        ms = (time.time() - t0) * 1000
        total_ms += ms
        total_chars += len(s)
        print(f"FR: {s}")
        print(f"EN: {en}   [{stop1}]")
        print(f"ZH: {zh}   [{stop2}]")
        print(f"    {ms:.0f} ms  {len(s) / (ms / 1000):.1f} char/s\n")

    print(f"total {total_ms:.0f} ms  avg {total_chars / (total_ms / 1000):.1f} char/s  chars={total_chars}")
    try:
        import psutil
        print(f"rss {psutil.Process().memory_info().rss / 1048576:.0f} MB")
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

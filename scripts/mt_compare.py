#!/usr/bin/env python
r"""端侧两套本地翻译引擎的对比跑分：OPUS-MT 两段级联 vs NLLB-600M 单跳。

两个引擎都是 `models/onnx/` 下导出的 int8 ONNX，解码逻辑与手机端
`android-app/.../cloud/OrtMt.kt` 完全一致（`scripts/mt_decode.py`）。

用法：
    python scripts/mt_compare.py
    python scripts/mt_compare.py --texts-file logs/sents.txt --threads 4
"""

from __future__ import annotations

import argparse
import os
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from transformers import AutoTokenizer

from mt_decode import clean, decode_loop, split_clauses
from mt_bans import banned_for

ROOT = Path(__file__).resolve().parent.parent
ONNX = ROOT / "models" / "onnx"

TEXTS = [
    "Bonjour et bienvenue dans cet atelier de transcription.",
    "La qualité du son reste claire et naturelle.",
    "Cette réunion de pharmacovigilance se tient à Clermont-Ferrand.",
    "Nous évaluons Sherpa-ONNX sur un Qualcomm Snapdragon 8 Elite, avec un pipeline entièrement local.",
    "Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.",
    "Nous testons aujourd'hui la reconnaissance vocale en français, tirement en local, sur le processeur du téléphone.",
]


def sess(path: Path, threads: int) -> ort.InferenceSession:
    so = ort.SessionOptions()
    so.intra_op_num_threads = threads
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    return ort.InferenceSession(str(path), so, providers=["CPUExecutionProvider"])


def file_of(d: Path, name: str) -> Path:
    q = d / name.replace(".onnx", ".int8.onnx")
    return q if q.exists() else d / name


class Stage:
    def __init__(self, d: Path, threads: int):
        self.enc = sess(file_of(d, "encoder.onnx"), threads)
        self.dec = sess(file_of(d, "decoder.onnx"), threads)
        self.tok = AutoTokenizer.from_pretrained(str(d))
        self.bytes = file_of(d, "encoder.onnx").stat().st_size + file_of(d, "decoder.onnx").stat().st_size
        self.banned = banned_for(self.tok)

    def run(self, text: str, start: int, max_new: int) -> str:
        """整句一次解码。fr→en 用这个——Marian 的 fr→en 是强侧，实测整句最准，
        分段反而会把 `Clermont-Ferrand` 这类专名切坏。"""
        b = self.tok(text, return_tensors="np", truncation=True, max_length=192)
        ids = b["input_ids"].astype(np.int64)
        mask = b["attention_mask"].astype(np.int64)
        hidden = self.enc.run(None, {"input_ids": ids, "attention_mask": mask})[0]
        out, stop = decode_loop(
            self.dec, hidden, mask, [start], int(self.tok.eos_token_id),
            max_new=max_new, strip=lambda o: self.tok.decode(o, skip_special_tokens=True),
            banned_ids=self.banned,
        )
        self.last_stop = f"{stop}/{len(out)}"
        return clean(self.tok.decode(out, skip_special_tokens=True))

    def run_split(self, text: str, start: int, max_new: int) -> str:
        """按分句切分逐段解码。en→zh 用这个——整句会在逗号后自认为说完。"""
        outs = []
        stops = []
        for part in split_clauses(text):
            outs.append(self.run(part, start, max_new))
            stops.append(self.last_stop)
        self.last_stop = "+".join(stops)
        return " ".join(outs).replace("  ", " ")


class Nllb:
    def __init__(self, d: Path, threads: int, src_lang: str, tgt_lang: str):
        self.enc = sess(file_of(d, "encoder.onnx"), threads)
        self.dec = sess(file_of(d, "decoder.onnx"), threads)
        self.tok = AutoTokenizer.from_pretrained(str(d), src_lang=src_lang)
        self.tgt = tgt_lang
        self.start = int(self.tok.eos_token_id)
        self.bytes = file_of(d, "encoder.onnx").stat().st_size + file_of(d, "decoder.onnx").stat().st_size
        self.banned = banned_for(self.tok)

    def run(self, text: str, max_new: int) -> str:
        outs = []
        stops = []
        start = [self.start, int(self.tok.convert_tokens_to_ids(self.tgt))]
        for part in split_clauses(text):
            b = self.tok(part, return_tensors="np", truncation=True, max_length=192)
            ids = b["input_ids"].astype(np.int64)
            mask = b["attention_mask"].astype(np.int64)
            hidden = self.enc.run(None, {"input_ids": ids, "attention_mask": mask})[0]
            out, stop = decode_loop(
                self.dec, hidden, mask, start, int(self.tok.eos_token_id),
                max_new=max_new, strip=lambda o: self.tok.decode(o, skip_special_tokens=True),
                banned_ids=self.banned,
            )
            stops.append(f"{stop}/{len(out)}")
            outs.append(clean(self.tok.decode(out, skip_special_tokens=True)))
        self.last_stop = "+".join(stops)
        return "".join(outs)


def rss() -> float:
    try:
        import psutil
        return psutil.Process().memory_info().rss / 1048576
    except Exception:
        return 0.0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--texts-file", default="")
    ap.add_argument("--skip-opus", action="store_true")
    ap.add_argument("--skip-nllb", action="store_true")
    args = ap.parse_args()

    texts = TEXTS
    if args.texts_file:
        texts = [l.strip() for l in Path(args.texts_file).read_text(encoding="utf-8").splitlines() if l.strip()]

    rows = []

    if not args.skip_opus:
        t0 = time.time()
        a = Stage(ONNX / "opus-fr-en", args.threads)
        b = Stage(ONNX / "opus-en-zh", args.threads)
        load = (time.time() - t0) * 1000
        base_rss = rss()
        print(f"== OPUS-MT 两段  load {load:.0f} ms  weights {(a.bytes + b.bytes) / 1e6:.0f} MB  rss {base_rss:.0f} MB")
        for t in texts:
            t1 = time.time()
            en = a.run(t, a.tok.pad_token_id, 40)
            zh = b.run_split(en, b.tok.pad_token_id, 40)
            ms = (time.time() - t1) * 1000
            rows.append(("opus", t, en, zh, ms))
            print(f"  [{ms:6.0f} ms {len(t) / (ms / 1000):6.1f} c/s] {zh}")
        print(f"   rss after {rss():.0f} MB\n")

    if not args.skip_nllb:
        d = ONNX / "nllb-600m"
        if not (filename := file_of(d, "encoder.onnx")).exists():
            print(f"== NLLB 跳过：{(ONNX / 'nllb-600m')} 里没有 encoder")
        else:
            t0 = time.time()
            n = Nllb(d, args.threads, "fra_Latn", "zho_Hans")
            load = (time.time() - t0) * 1000
            print(f"== NLLB-600M  load {load:.0f} ms  weights {n.bytes / 1e6:.0f} MB  rss {rss():.0f} MB")
            for t in texts:
                t1 = time.time()
                zh = n.run(t, 64)
                ms = (time.time() - t1) * 1000
                rows.append(("nllb", t, "", zh, ms))
                print(f"  [{ms:6.0f} ms {len(t) / (ms / 1000):6.1f} c/s] {zh}   <{n.last_stop}>")
            print(f"   rss after {rss():.0f} MB\n")

    if not rows:
        return 0

    print("== 对照表（同一句，两引擎）")
    by_src: dict[str, dict] = {}
    for eng, src, en, zh, ms in rows:
        by_src.setdefault(src, {})[eng] = (zh, ms, en)

    for src, got in by_src.items():
        print(f"\nSRC  {src}")
        for eng in ("opus", "nllb"):
            if eng not in got:
                continue
            zh, ms, en = got[eng]
            print(f"  {eng:4s} {ms:6.0f} ms  {zh}")
            if en:
                print(f"       (en) {en}")

    for eng in ("opus", "nllb"):
        sub = [(zh, ms) for e, _, _, zh, ms in rows if e == eng]
        if sub:
            total_ms = sum(m for _, m in sub)
            chars = sum(len(t) for e, t, _, _, _ in rows if e == eng)
            print(f"\n{eng}: {total_ms:.0f} ms / {chars} chars → {chars / (total_ms / 1000):.1f} char/s, "
                  f"avg {total_ms / len(sub):.0f} ms/sentence")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

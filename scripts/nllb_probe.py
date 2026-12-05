#!/usr/bin/env python
"""本地离线翻译：NLLB-200-distilled-600M (CTranslate2 int8) 法→中，句子级流水线。

用法：
    python scripts/nllb_probe.py
"""
from __future__ import annotations

import os
import re
import time

import ctranslate2
from tokenizers import Tokenizer

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL_DIR = os.path.join(ROOT, "models", "nllb-600m-ct2-int8")
TOK_DIR = os.path.join(ROOT, "models", "nllb-tokenizer")

SAMPLES = {
    "demo": (
        "Bonjour et bienvenue dans cet atelier de transcription. "
        "Nous testons aujourd'hui la reconnaissance vocale en français, "
        "tirement en local, sur le processeur du téléphone. "
        "La qualité du son reste claire et naturelle."
    ),
    "terms": (
        "Bonjour à toutes et à tous. Cette réunion de pharmacovigilance se tient à Clermont-Ferrand. "
        "Nous évaluons Sherpa ONNX sur un Qualcomm Snapdragon 8 Elite, avec un pipeline entièrement local. "
        "Nous parlerons aussi de l'effet indésirable rare et du dossier d'AMM déposé en mars."
    ),
    "short": "Le dossier d'AMM a été déposé en mars.",
    "wrong_word": "Nous testons la reconnaissance vocale en français, tirement en local.",
}

SPLIT = re.compile(r"(?<=[.!?…])\s+")


def split_sentences(text: str) -> list[str]:
    parts = [p.strip() for p in SPLIT.split(text.strip()) if p.strip()]
    return parts or [text.strip()]


class LocalTranslator:
    def __init__(self, intra_threads: int = 4) -> None:
        self.tok = Tokenizer.from_file(os.path.join(TOK_DIR, "tokenizer.json"))
        self.tr = ctranslate2.Translator(
            MODEL_DIR, device="cpu", compute_type="int8",
            intra_threads=intra_threads, inter_threads=1,
        )
        self.src_id = self.tok.token_to_id("fra_Latn")

    def translate(self, text: str, tgt_code: str = "zho_Hans") -> tuple[str, float]:
        t0 = time.time()
        sents = split_sentences(text)
        batch = []
        for s in sents:
            ids = [self.src_id] + list(self.tok.encode(s).ids)
            batch.append([self.tok.id_to_token(i) for i in ids if self.tok.id_to_token(i)])
        out = self.tr.translate_batch(
            batch,
            target_prefix=[[tgt_code]] * len(batch),
            beam_size=4,
            max_decoding_length=256,
            length_penalty=1.0,
            repetition_penalty=1.05,
        )
        pieces = []
        for r in out:
            ids = [self.tok.token_to_id(t) for t in r.hypotheses[0] if t != tgt_code]
            ids = [i for i in ids if i is not None]
            pieces.append(self.tok.decode(ids, skip_special_tokens=True).strip())
        ms = (time.time() - t0) * 1000
        return " ".join(pieces), ms


def main() -> int:
    t0 = time.time()
    lt = LocalTranslator()
    print(f"load {time.time() - t0:.1f}s  vocab={lt.tok.get_vocab_size()}")

    total_chars = 0
    total_ms = 0.0
    for name, text in SAMPLES.items():
        zh, ms = lt.translate(text)
        total_chars += len(text)
        total_ms += ms
        print(f"\n--- {name}  {len(text)} chars  {ms:.0f} ms  {len(text) / (ms / 1000):.1f} char/s")
        print(f"  FR: {text}")
        print(f"  ZH: {zh}")

    en, _ = lt.translate("Le dossier d'AMM a été déposé en mars.", tgt_code="eng_Latn")
    print("\n  FR->EN:", en)
    print(f"\n合计 {total_chars} chars / {total_ms:.0f} ms = {total_chars / (total_ms / 1000):.1f} char/s")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

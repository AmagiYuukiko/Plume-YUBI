r"""Probe Qwen3-ASR on sherpa-onnx 2.0.3: hotword format, per-stream overrides, term accuracy.

    .\.venv\Scripts\python.exe scripts\qwen_probe.py [--dir models\sherpa-onnx-qwen3-asr-1.7B-int8]
                                                    [--wav samples\french_terms.wav]

Answers three questions and prints the evidence:
  1. what `hotwords` wants (comma separated terms) and how much it changes the text
  2. whether `stream.set_option("hotwords"/"language"/...)` works per stream
     (if it does, editing the prompt needs no recognizer rebuild)
  3. how the model handles proper nouns with and without the prompt
Also transcodes nothing: pass a 16 kHz mono wav.
"""
from __future__ import annotations

import argparse
import gc
import re
import time
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx as so

ROOT = Path(__file__).resolve().parents[1]
TERMS = ["Sherpa-ONNX", "Qualcomm Snapdragon", "pharmacovigilance", "Clermont-Ferrand"]
HOTWORD_STRING = ",".join(TERMS)
CHECK = {
    "Sherpa": r"sherpa",
    "Snapdragon": r"snapdragon",
    "pharmacovigilance": r"pharmaco",
    "Clermont": r"clermont",
    "AMM": r"\bamm\b",
}


def load_wav(path: Path):
    with wave.open(str(path), "rb") as w:
        sr, ch, n = w.getframerate(), w.getnchannels(), w.getnframes()
        x = np.frombuffer(w.readframes(n), dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    return sr, x


REQUIRED = ["conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer"]


def complete(d: Path) -> bool:
    return all((d / f).exists() for f in REQUIRED)


def find_dir(arg: str | None) -> Path:
    if arg:
        p = Path(arg)
        p = p if p.is_absolute() else ROOT / p
        if not complete(p):
            raise SystemExit(f"{p} is incomplete (need {REQUIRED})")
        return p
    cands = sorted((ROOT / "models").glob("sherpa-onnx-qwen3-asr-*"))
    ready = [c for c in cands if complete(c)]
    if not ready:
        raise SystemExit(
            "no complete qwen3-asr model directory under models/ "
            f"(candidates: {[c.name for c in cands]})"
        )
    prefer = [c for c in ready if "1.7B" in c.name] or ready
    return prefer[0]


def build(d: Path, threads: int, hotwords: str):
    return so.OfflineRecognizer.from_qwen3_asr(
        conv_frontend=str(d / "conv_frontend.onnx"),
        encoder=str(d / "encoder.int8.onnx"),
        decoder=str(d / "decoder.int8.onnx"),
        tokenizer=str(d / "tokenizer"),
        num_threads=threads,
        hotwords=hotwords,
    )


def run(rec, sr: int, x: np.ndarray, stream_option: dict | None = None):
    s = rec.create_stream()
    applied = {}
    for k, v in (stream_option or {}).items():
        try:
            s.set_option(k, v)
            applied[k] = True
        except Exception as exc:  # noqa: BLE001
            applied[k] = f"ERR {type(exc).__name__}: {exc}"
    s.accept_waveform(sr, x)
    t0 = time.perf_counter()
    rec.decode_stream(s)
    ms = (time.perf_counter() - t0) * 1000
    return s.result.text.strip(), ms, applied


def hits(text: str) -> str:
    low = text.lower()
    got = [name for name, pat in CHECK.items() if re.search(pat, low)]
    return f"{len(got)}/{len(CHECK)} terms -> {', '.join(got) if got else 'none'}"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default=None)
    ap.add_argument("--wav", default=str(ROOT / "samples" / "french_terms.wav"))
    ap.add_argument("--threads", type=int, default=4)
    args = ap.parse_args()

    d = find_dir(args.dir)
    wav = Path(args.wav)
    sr, x = load_wav(wav)
    dur = len(x) / sr
    print("=" * 88)
    print(f"Qwen3-ASR probe — dir={d.name}  wav={wav.name} {dur:.2f}s  threads={args.threads}")
    for f in ("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx"):
        p = d / f
        print(f"  {f:24s} {'OK' if p.exists() else 'MISSING':8s} {(p.stat().st_size if p.exists() else 0)/1e6:9.1f} MB")
    print(f"  hotwords string = {HOTWORD_STRING!r}")
    print("=" * 88)

    print("\n[1] no hotwords (baseline)")
    t0 = time.perf_counter()
    rec = build(d, args.threads, "")
    print(f"    built in {(time.perf_counter() - t0) * 1000:.0f} ms")
    base_text, base_ms, _ = run(rec, sr, x)
    print(f"    {base_ms:.0f} ms  RTF {base_ms / 1000 / dur:.3f}")
    print(f"    {base_text}")
    print(f"    {hits(base_text)}")

    print("\n[2] per-stream set_option probes on the SAME recognizer")
    for key, val in (
        ("hotwords", HOTWORD_STRING),
        ("language", "fr"),
        ("context", "réunion de pharmacovigilance à Clermont-Ferrand"),
        ("prompt", "pharmacovigilance"),
    ):
        text, ms, applied = run(rec, sr, x, {key: val})
        ok = applied.get(key)
        print(f"    set_option({key!r}) -> {ok}")
        if ok is True and key == "hotwords":
            print(f"      {text}")
            print(f"      {hits(text)}  ({ms:.0f} ms)")

    del rec
    gc.collect()

    print("\n[3] build-time hotwords")
    t0 = time.perf_counter()
    rec2 = build(d, args.threads, HOTWORD_STRING)
    print(f"    built in {(time.perf_counter() - t0) * 1000:.0f} ms")
    hot_text, hot_ms, _ = run(rec2, sr, x)
    print(f"    {hot_ms:.0f} ms  RTF {hot_ms / 1000 / dur:.3f}")
    print(f"    {hot_text}")
    print(f"    {hits(hot_text)}")
    del rec2
    gc.collect()

    print("\n" + "=" * 88)
    print("SUMMARY")
    print(f"  baseline : {hits(base_text)}")
    print(f"  hotwords : {hits(hot_text)}")
    print(f"  RTF      : {base_ms / 1000 / dur:.3f} base / {hot_ms / 1000 / dur:.3f} hot")
    print("=" * 88)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

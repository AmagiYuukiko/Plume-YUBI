r"""Probe whether per-stream `set_option("language", ...)` actually works in sherpa-onnx 2.0.3.

Run after the models are downloaded:

    .\.venv\Scripts\python.exe scripts\lang_probe.py

It checks, for whisper-turbo and cohere-2b:
  1. does `stream.set_option("language", "xx")` raise?
  2. does a locked-fr recognizer change its output when the stream is forced to "en"?
  3. what does the same audio look like with language auto / en?
"""
from __future__ import annotations

import time
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx

BASE = Path(__file__).resolve().parents[1]
M = BASE / "models"
WAV = BASE / "samples" / "french_demo.wav"
WHISPER = M / "sherpa-onnx-whisper-turbo"
COHERE = M / "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01"


def read_wav(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def run(rec, samples: np.ndarray, set_lang: str | None) -> tuple[str, str]:
    s = rec.create_stream()
    note = ""
    if set_lang is not None:
        try:
            s.set_option("language", set_lang)
            note = "set_option ok"
        except Exception as exc:  # noqa: BLE001
            note = f"set_option raised {type(exc).__name__}: {exc}"
    s.accept_waveform(16000, samples)
    rec.decode_stream(s)
    return (s.result.text or "").strip(), note


def whisper(language: str):
    return sherpa_onnx.OfflineRecognizer.from_whisper(
        encoder=str(WHISPER / "turbo-encoder.int8.onnx"),
        decoder=str(WHISPER / "turbo-decoder.int8.onnx"),
        tokens=str(WHISPER / "turbo-tokens.txt"),
        language=language,
        task="transcribe",
        num_threads=4,
        provider="cpu",
    )


def cohere(language: str):
    return sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(
        encoder=str(COHERE / "encoder.int8.onnx"),
        decoder=str(COHERE / "decoder.int8.onnx"),
        tokens=str(COHERE / "tokens.txt"),
        num_threads=4,
        language=language,
        use_punct=True,
        use_itn=True,
        provider="cpu",
    )


def main() -> int:
    samples = read_wav(WAV)
    print(f"audio: {samples.size/16000:.2f} s")
    print("=" * 80)

    ok_w = (WHISPER / "turbo-encoder.int8.onnx").exists()
    ok_c = (COHERE / "encoder.int8.onnx").exists()

    if ok_w:
        for lang in ("fr", ""):
            rec = whisper(lang)
            t0 = time.perf_counter()
            text, note = run(rec, samples, None)
            print(f"[whisper built lang='{lang}'] {text!r} ({1000*(time.perf_counter()-t0):.0f} ms)")
            del rec
        rec = whisper("fr")
        for forced in ("en", "fr"):
            text, note = run(rec, samples, forced)
            print(f"[whisper fr-built, stream option language={forced}] {text!r}  ({note})")
        del rec

    if ok_c:
        for forced in ("fr", "en"):
            rec = cohere("fr")
            text, note = run(rec, samples, forced)
            print(f"[cohere fr-built, stream option language={forced}] {text!r}  ({note})")
            del rec
    print("=" * 80)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

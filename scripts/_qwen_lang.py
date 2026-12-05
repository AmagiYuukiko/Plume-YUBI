r"""Does set_option("language", ...) actually change Qwen3-ASR output? (it accepts any key)"""
from __future__ import annotations

import sys
import time
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx as so

ROOT = Path(__file__).resolve().parents[1]
D = ROOT / "models" / "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25"
WAV = ROOT / "samples" / "french_terms.wav"

with wave.open(str(WAV), "rb") as w:
    sr = w.getframerate()
    x = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0

rec = so.OfflineRecognizer.from_qwen3_asr(
    conv_frontend=str(D / "conv_frontend.onnx"),
    encoder=str(D / "encoder.int8.onnx"),
    decoder=str(D / "decoder.int8.onnx"),
    tokenizer=str(D / "tokenizer"),
    num_threads=4,
)

for opt in (None, ("language", "en"), ("language", "zh"), ("prompt", "Traduis en anglais.")):
    s = rec.create_stream()
    note = "none"
    if opt:
        try:
            s.set_option(*opt)
            note = f"{opt[0]}={opt[1]!r} accepted"
        except Exception as exc:  # noqa: BLE001
            note = f"{opt[0]} error {exc}"
    s.accept_waveform(sr, x)
    t0 = time.perf_counter()
    rec.decode_stream(s)
    ms = (time.perf_counter() - t0) * 1000
    print(f"\n[{note}] {ms:.0f} ms")
    print("   ", s.result.text[:220])

print("\nlanguage option present in docs:", "language" in (so.OfflineRecognizer.from_qwen3_asr.__doc__ or ""))
sys.exit(0)

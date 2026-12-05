#!/usr/bin/env python
"""对比新候选模型（canary-180m / parakeet-ultra）与现有模型（parakeet-v3 / cohere）的法语表现。

用法：
    python scripts/newmodel_probe.py
"""
from __future__ import annotations

import gc
import os
import re
import sys
import time
import wave

import numpy as np
import psutil
import sherpa_onnx

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODELS = os.path.join(ROOT, "models")
SAMPLES = os.path.join(ROOT, "samples")

TERMS = ["sherpa", "snapdragon", "pharmacovigilance", "clermont", "amm"]


def read_wav(path: str) -> tuple[np.ndarray, int]:
    with wave.open(path, "rb") as f:
        assert f.getnchannels() == 1, "need mono"
        assert f.getsampwidth() == 2, "need s16le"
        rate = f.getframerate()
        data = f.readframes(f.getnframes())
    return np.frombuffer(data, dtype=np.int16).astype(np.float32) / 32768.0, rate


def build(name: str, threads: int):
    if name == "canary-180m":
        d = os.path.join(MODELS, "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8")
        return sherpa_onnx.OfflineRecognizer.from_nemo_canary(
            encoder=os.path.join(d, "encoder.int8.onnx"),
            decoder=os.path.join(d, "decoder.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            src_lang="fr", tgt_lang="fr",
            num_threads=threads,
            provider="cpu",
            decoding_method="greedy_search",
        )
    if name == "parakeet-v3":
        d = os.path.join(MODELS, "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
        return sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=os.path.join(d, "encoder.int8.onnx"),
            decoder=os.path.join(d, "decoder.int8.onnx"),
            joiner=os.path.join(d, "joiner.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            num_threads=threads, provider="cpu",
            decoding_method="greedy_search", model_type="nemo_transducer",
        )
    if name == "parakeet-ultra":
        d = os.path.join(MODELS, "sherpa-onnx-nemo-parakeet-tdt-0.6b-ultra-int8")
        return sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=os.path.join(d, "encoder.int8.onnx"),
            decoder=os.path.join(d, "decoder.int8.onnx"),
            joiner=os.path.join(d, "joiner.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            num_threads=threads, provider="cpu",
            decoding_method="greedy_search", model_type="nemo_transducer",
        )
    if name == "omnilingual-1b":
        d = os.path.join(MODELS, "sherpa-onnx-omnilingual-asr-1600-languages-1B-ctc-v2-int8-2026-02-05")
        return sherpa_onnx.OfflineRecognizer.from_omnilingual_asr_ctc(
            model=os.path.join(d, "model.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            num_threads=threads, provider="cpu",
            decoding_method="greedy_search",
        )
    if name == "cohere-2b":
        d = os.path.join(MODELS, "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01")
        return sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(
            encoder=os.path.join(d, "encoder.int8.onnx"),
            decoder=os.path.join(d, "decoder.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            num_threads=threads, provider="cpu",
            language="fr", use_punct=True, use_itn=True,
            decoding_method="greedy_search",
        )
    raise SystemExit("unknown model " + name)


def main() -> int:
    threads = 4
    proc = psutil.Process()
    audio_sets = [
        ("french_demo.wav", os.path.join(SAMPLES, "french_demo.wav")),
        ("french_terms.wav", os.path.join(SAMPLES, "french_terms.wav")),
    ]
    results: list[tuple[str, str, str, float, float, float, int]] = []

    for name in ("parakeet-v3", "parakeet-ultra", "canary-180m", "omnilingual-1b", "cohere-2b"):
        t0 = time.time()
        try:
            rec = build(name, threads)
        except Exception as exc:  # noqa: BLE001
            print(f"[{name}] BUILD FAILED: {exc}")
            continue
        load_ms = (time.time() - t0) * 1000.0
        rss_after_load = proc.memory_info().rss / 1048576
        print(f"\n=== {name}  threads={threads}  load={load_ms:.0f} ms  rss={rss_after_load:.0f} MB")

        for label, path in audio_sets:
            if not os.path.exists(path):
                continue
            samples, rate = read_wav(path)
            assert rate == 16000, rate
            dur = len(samples) / rate
            t1 = time.time()
            stream = rec.create_stream()
            stream.accept_waveform(sample_rate=16000, waveform=samples)
            rec.decode_stream(stream)
            text = stream.result.text.strip()
            ms = (time.time() - t1) * 1000.0
            rtf = ms / 1000.0 / dur
            rss = proc.memory_info().rss / 1048576
            low = text.lower()
            hit = sum(1 for t in TERMS if t in low)
            print(f"  [{label} {dur:.2f}s] {ms:.0f} ms  RTF {rtf:.3f}  rss {rss:.0f} MB  terms {hit}/{len(TERMS)}")
            print(f"    {text}")
            results.append((name, label, text, ms, rtf, dur, hit))

        del rec
        gc.collect()

    print("\n=== 汇总")
    for name, label, _text, ms, rtf, dur, hit in results:
        print(f"{name:16s} {label:16s} {dur:6.2f}s {ms:8.0f} ms  RTF {rtf:6.3f}  术语 {hit}/{len(TERMS)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

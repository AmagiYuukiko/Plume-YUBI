"""Acceptance: compare all 4 models on a non-TTS French clip (cohere test_wavs/fr.wav).

    .\\.venv\\Scripts\\python.exe scripts\\accept_compare.py [wav] [--threads 4]

The clip is a real human recording, so it is the fairest cross-model sanity check
we have without a labelled corpus.
"""
import gc
import os
import sys
import time
import wave

import numpy as np
import sherpa_onnx as so

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
M = os.path.join(ROOT, "models")
CO = os.path.join(M, "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01")
WH = os.path.join(M, "sherpa-onnx-whisper-turbo")
PK = os.path.join(M, "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
QWEN_CANDIDATES = [
    os.path.join(M, "sherpa-onnx-qwen3-asr-1.7B-int8"),
    os.path.join(M, "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25"),
]


def qwen_dir() -> str:
    for cand in QWEN_CANDIDATES:
        if all(
            os.path.exists(os.path.join(cand, f))
            for f in ("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer")
        ):
            return cand
    return QWEN_CANDIDATES[-1]


QW = qwen_dir()

args = [a for a in sys.argv[1:]]
THREADS = 4
HOTWORDS = ""
if "--threads" in args:
    i = args.index("--threads")
    THREADS = int(args[i + 1])
    del args[i : i + 2]
if "--hotwords" in args:
    i = args.index("--hotwords")
    HOTWORDS = args[i + 1]
    del args[i : i + 2]
WAV = args[0] if args else os.path.join(CO, "test_wavs", "fr.wav")


def load_wav(p):
    with wave.open(p) as w:
        sr, ch, n = w.getframerate(), w.getnchannels(), w.getnframes()
        x = np.frombuffer(w.readframes(n), dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    return sr, x


BUILDERS = {
    "cohere-2b": lambda: so.OfflineRecognizer.from_cohere_transcribe(
        encoder=f"{CO}/encoder.int8.onnx", decoder=f"{CO}/decoder.int8.onnx",
        tokens=f"{CO}/tokens.txt", num_threads=THREADS, language="fr"),
    "whisper-turbo": lambda: so.OfflineRecognizer.from_whisper(
        encoder=f"{WH}/turbo-encoder.int8.onnx", decoder=f"{WH}/turbo-decoder.int8.onnx",
        tokens=f"{WH}/turbo-tokens.txt", language="fr", num_threads=THREADS),
    "parakeet-0.6b": lambda: so.OfflineRecognizer.from_transducer(
        encoder=f"{PK}/encoder.int8.onnx", decoder=f"{PK}/decoder.int8.onnx",
        joiner=f"{PK}/joiner.int8.onnx", tokens=f"{PK}/tokens.txt",
        num_threads=THREADS, model_type="nemo_transducer"),
    "qwen3-asr": lambda: so.OfflineRecognizer.from_qwen3_asr(
        conv_frontend=f"{QW}/conv_frontend.onnx", encoder=f"{QW}/encoder.int8.onnx",
        decoder=f"{QW}/decoder.int8.onnx", tokenizer=f"{QW}/tokenizer",
        num_threads=THREADS, hotwords=HOTWORDS),
}

sr, x = load_wav(WAV)
dur = len(x) / sr
print(f"wav={WAV}  dur={dur:.2f}s sr={sr}  threads={THREADS}")
print(f"qwen dir={os.path.basename(QW)}  hotwords={HOTWORDS or '(none)'}")
rows = []
for name, build in BUILDERS.items():
    try:
        rec = build()
        s = rec.create_stream()
        s.accept_waveform(sr, x)
        t = time.perf_counter()
        rec.decode_stream(s)
        ms = (time.perf_counter() - t) * 1000
        text = s.result.text.strip()
        print(f"[{name}] {ms:.0f} ms RTF {ms/1000/dur:.3f}\n    {text}")
        rows.append((name, ms, text))
        del rec, s
    except Exception as exc:  # noqa: BLE001
        print(f"[{name}] ERROR {type(exc).__name__}: {exc}")
        rows.append((name, 0.0, f"<error: {exc}>"))
    gc.collect()

print("-" * 80)
print(f"{'model':<16}{'ms':>9}{'RTF':>8}   text")
for name, ms, text in rows:
    print(f"{name:<16}{ms:>9.0f}{ms/1000/dur:>8.3f}   {text[:70]}")

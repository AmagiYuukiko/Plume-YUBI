r"""Self-check: transcribe samples/french_demo.wav with all three INT8 models (2 and 4 threads).

    .\.venv\Scripts\python.exe scripts\self_check.py [--models cohere-2b,whisper-turbo,parakeet-0.6b]
"""
from __future__ import annotations

import argparse
import gc
import json
import sys
import time
import wave
from pathlib import Path

import numpy as np
import psutil
import sherpa_onnx

BASE = Path(__file__).resolve().parents[1]
MODELS_DIR = BASE / "models"
VAD_PATH = MODELS_DIR / "silero_vad.onnx"
WAV = BASE / "samples" / "french_demo.wav"
RESULT_JSON = BASE / "logs" / "self_check.json"

SPECS = {
    "cohere-2b": {
        "label": "Cohere Transcribe 2B INT8",
        "dir": MODELS_DIR / "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01",
        "files": ["encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"],
        "optional": ["encoder.int8.onnx.data", "decoder.int8.onnx.data"],
        "kind": "cohere",
        "language": "fr",
    },
    "whisper-turbo": {
        "label": "Whisper Large-v3-Turbo INT8",
        "dir": MODELS_DIR / "sherpa-onnx-whisper-turbo",
        "files": ["turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"],
        "kind": "whisper",
        "language": "fr",
    },
    "parakeet-0.6b": {
        "label": "NeMo Parakeet TDT 0.6B v3 INT8",
        "dir": MODELS_DIR / "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        "files": ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"],
        "kind": "parakeet",
        "language": "",
    },
    "qwen3-asr-1.7b": {
        "label": "Qwen3-ASR INT8",
        "dir": MODELS_DIR / "sherpa-onnx-qwen3-asr-1.7B-int8",
        "dirs": [
            MODELS_DIR / "sherpa-onnx-qwen3-asr-1.7B-int8",
            MODELS_DIR / "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
        ],
        "files": ["conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer"],
        "kind": "qwen",
        "language": "",
        "hotwords": "",
    },
}


def spec_dir(spec: dict) -> Path:
    for cand in spec.get("dirs") or [spec["dir"]]:
        if all((cand / f).exists() for f in spec["files"]):
            return cand
    return (spec.get("dirs") or [spec["dir"]])[-1]


def rss_mb() -> float:
    return psutil.Process().memory_info().rss / 1e6


def peak_mb() -> float:
    return psutil.Process().memory_info().peak_wset / 1e6


def read_wav(path: Path) -> tuple[np.ndarray, int]:
    with wave.open(str(path), "rb") as w:
        assert w.getsampwidth() == 2, "expect 16-bit PCM"
        ch, sr, n = w.getnchannels(), w.getframerate(), w.getnframes()
        raw = w.readframes(n)
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    return x, sr


def available(model_id: str) -> bool:
    spec = SPECS[model_id]
    return all((spec_dir(spec) / f).exists() for f in spec["files"])


def build(model_id: str, num_threads: int, hotwords: str = ""):
    spec = SPECS[model_id]
    d: Path = spec_dir(spec)
    t0 = time.perf_counter()
    if spec["kind"] == "cohere":
        rec = sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(
            encoder=str(d / "encoder.int8.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            tokens=str(d / "tokens.txt"),
            num_threads=num_threads,
            language=spec["language"] or "fr",
            use_punct=True,
            use_itn=True,
            provider="cpu",
        )
    elif spec["kind"] == "whisper":
        rec = sherpa_onnx.OfflineRecognizer.from_whisper(
            encoder=str(d / "turbo-encoder.int8.onnx"),
            decoder=str(d / "turbo-decoder.int8.onnx"),
            tokens=str(d / "turbo-tokens.txt"),
            language=spec["language"],
            task="transcribe",
            num_threads=num_threads,
            provider="cpu",
        )
    elif spec["kind"] == "qwen":
        rec = sherpa_onnx.OfflineRecognizer.from_qwen3_asr(
            conv_frontend=str(d / "conv_frontend.onnx"),
            encoder=str(d / "encoder.int8.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            tokenizer=str(d / "tokenizer"),
            num_threads=num_threads,
            hotwords=hotwords,
        )
    else:
        rec = sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=str(d / "encoder.int8.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            joiner=str(d / "joiner.int8.onnx"),
            tokens=str(d / "tokens.txt"),
            num_threads=num_threads,
            sample_rate=16000,
            feature_dim=80,
            decoding_method="greedy_search",
            model_type="nemo_transducer",
            provider="cpu",
        )
    return rec, (time.perf_counter() - t0) * 1000


def transcribe(rec, samples: np.ndarray) -> tuple[str, float]:
    t0 = time.perf_counter()
    s = rec.create_stream()
    s.accept_waveform(16000, samples)
    rec.decode_stream(s)
    return (s.result.text or "").strip(), (time.perf_counter() - t0) * 1000


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default="cohere-2b,whisper-turbo,parakeet-0.6b,qwen3-asr-1.7b")
    ap.add_argument("--threads", default="2,4")
    ap.add_argument("--hotwords", default="", help="只有 qwen 会用到；逗号分隔术语")
    args = ap.parse_args()
    wanted = [m.strip() for m in args.models.split(",") if m.strip()]
    threads_list = [int(t) for t in args.threads.split(",") if t.strip()]

    print("=" * 84)
    print("FR Workbench — 4-model self check")
    print("=" * 84)
    print(f"python      : {sys.version.split()[0]}")
    print(f"sherpa-onnx : {getattr(sherpa_onnx, '__version__', 'n/a')}")
    for mid in wanted:
        spec = SPECS[mid]
        print(f"[{mid}] {spec['label']}")
        print(f"  dir: {spec_dir(spec).name}  available={available(mid)}")
        for f in spec["files"]:
            p = spec_dir(spec) / f
            if p.is_dir():
                n = len(list(p.glob("*")))
                print(f"    {f:28s} {'OK(dir)':8s} {n} file(s) 0.00 MB")
                continue
            print(f"    {f:28s} {'OK' if p.exists() else 'MISSING':8s} {(p.stat().st_size if p.exists() else 0)/1e6:9.2f} MB")
        for f in spec.get("optional", []):
            p = spec_dir(spec) / f
            print(f"    {f:28s} {'OK' if p.exists() else '(optional, absent)':8s} {(p.stat().st_size if p.exists() else 0)/1e6:9.2f} MB")
    print(f"vad model   : {VAD_PATH.exists()}")
    samples, sr = read_wav(WAV)
    dur = samples.size / sr
    print(f"audio       : samples/french_demo.wav  {dur:.2f} s @ {sr} Hz")
    print(f"rss before  : {rss_mb():.1f} MB")
    print("-" * 84)

    rows: list[dict] = []
    for mid in wanted:
        if not available(mid):
            print(f"[{mid}] SKIP — model files missing")
            continue
        for th in threads_list:
            rec = None
            try:
                hw = args.hotwords if mid == "qwen3-asr-1.7b" else ""
                rec, load_ms = build(mid, th, hw)
                text, ms = transcribe(rec, samples)
                rtf = ms / 1000.0 / dur
                mem = rss_mb()
                rows.append(
                    {
                        "model": mid,
                        "threads": th,
                        "load_ms": round(load_ms, 1),
                        "infer_ms": round(ms, 1),
                        "rtf": round(rtf, 4),
                        "rss_mb": round(mem, 1),
                        "text": text,
                    }
                )
                print(f"[{mid} | threads={th}] load={load_ms:.0f} ms  infer={ms:.0f} ms  RTF={rtf:.3f}  RSS={mem:.1f} MB")
                print(f"  -> {text}")
            except Exception as exc:  # noqa: BLE001
                print(f"[{mid} | threads={th}] ERROR {type(exc).__name__}: {exc}")
            finally:
                rec = None
                gc.collect()
            print("-" * 84)
        gc.collect()

    # ---- VAD split sanity check using the lightest model ----
    if VAD_PATH.exists() and available("parakeet-0.6b"):
        cfg = sherpa_onnx.VadModelConfig()
        cfg.silero_vad.model = str(VAD_PATH)
        cfg.silero_vad.threshold = 0.5
        cfg.silero_vad.min_silence_duration = 0.4
        cfg.silero_vad.min_speech_duration = 0.25
        cfg.silero_vad.max_speech_duration = 15
        cfg.sample_rate = 16000
        cfg.num_threads = 1
        vad = sherpa_onnx.VoiceActivityDetector(cfg, buffer_size_in_seconds=60)
        segs: list[tuple[int, float, np.ndarray]] = []

        def drain() -> None:
            while not vad.empty():
                seg = vad.front
                if seg is None:
                    vad.pop()
                    continue
                start = int(seg.start)
                # pop() frees the segment audio: copy BEFORE popping
                chunk = np.array(seg.samples, dtype=np.float32)
                vad.pop()
                if chunk.size:
                    segs.append((start, chunk.size / 16000, chunk))

        step = 1600
        for i in range(0, samples.size, step):
            vad.accept_waveform(samples[i : i + step])
            drain()
        vad.flush()
        drain()
        print(f"[vad] {len(segs)} seg(s): " + ", ".join(f"{s/16000:.2f}s+{d:.2f}s" for s, d, _ in segs))
        rec, _ = build("parakeet-0.6b", 2)
        for idx, (s, d, chunk) in enumerate(segs):
            t, ms = transcribe(rec, chunk)
            print(f"[vad->asr #{idx}] {d:.2f}s -> {ms:.0f} ms RTF={ms/1000/d:.3f}")
            print(f"  -> {t}")

    print("=" * 84)
    print(f"{'model':<14}{'thr':>4}{'load ms':>10}{'infer ms':>10}{'RTF':>8}{'RSS MB':>10}   text")
    for r in rows:
        print(f"{r['model']:<14}{r['threads']:>4}{r['load_ms']:>10.0f}{r['infer_ms']:>10.0f}{r['rtf']:>8.3f}{r['rss_mb']:>10.1f}   {r['text'][:60]}")
    print("=" * 84)
    ok = bool(rows) and all(r["text"] for r in rows)
    print("SELF-CHECK:", "PASS" if ok else "FAIL (empty transcription)")
    print(f"peak RSS    : {peak_mb():.1f} MB")
    try:
        RESULT_JSON.parent.mkdir(parents=True, exist_ok=True)
        RESULT_JSON.write_text(json.dumps(rows, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"saved       : {RESULT_JSON}")
    except Exception as exc:  # noqa: BLE001
        print(f"saved       : failed ({exc})")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())

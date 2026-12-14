"""Plume 语笔桌面工作台 — FastAPI backend.

本地优先的多模型语音转写 + 翻译工作台：支持 Cohere / Whisper / Qwen3-ASR /
Canary 等 sherpa-onnx 模型（CPU 推理）+ Silero VAD，双轨草稿/定稿与云端翻译。
默认仅监听 127.0.0.1；绑定非回环地址时必须设置 `YUBI_WEB_TOKEN`，敏感配置与
密钥接口通过 `Authorization: Bearer <token>` 或 `X-Yubi-Token` 校验。
"""
from __future__ import annotations

import asyncio
import gc
import hmac
import io
import ipaddress
import json
import os
import queue
import struct
import sys
import threading
import time
import wave
from dataclasses import dataclass, asdict, fields
from pathlib import Path
from typing import Any, Dict, List, Optional

import numpy as np
import psutil
import sherpa_onnx
from fastapi import Depends, FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

from app import translate as gemini

BASE_DIR = Path(__file__).resolve().parents[1]
MODELS_DIR = BASE_DIR / "models"
MODEL_DIR = MODELS_DIR / "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
VAD_PATH = MODELS_DIR / "silero_vad.onnx"
SAMPLE_WAV = BASE_DIR / "samples" / "french_demo.wav"
STATIC_DIR = BASE_DIR / "static"

SAMPLE_RATE = 16000
BYTES_PER_SAMPLE = 2

# --------------------------------------------------------------------------- #
# network bind / token auth
# --------------------------------------------------------------------------- #

YUBI_WEB_TOKEN_ENV = "YUBI_WEB_TOKEN"
YUBI_WEB_HOST_ENV = "YUBI_WEB_HOST"


def is_loopback_host(host: Optional[str]) -> bool:
    h = str(host or "").strip().strip("[]").lower()
    if h in ("", "localhost"):
        return True
    try:
        return ipaddress.ip_address(h).is_loopback
    except ValueError:
        return False


def bound_host() -> str:
    env_host = os.environ.get(YUBI_WEB_HOST_ENV, "").strip()
    if env_host:
        return env_host
    argv = sys.argv[1:]
    for i, arg in enumerate(argv):
        if arg in ("--host", "-h") and i + 1 < len(argv):
            return argv[i + 1].strip()
        if arg.startswith("--host="):
            return arg.split("=", 1)[1].strip()
    return "127.0.0.1"


def web_token() -> str:
    return os.environ.get(YUBI_WEB_TOKEN_ENV, "").strip()


def _extract_bearer_token(request: Request) -> str:
    auth = request.headers.get("authorization", "").strip()
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return request.headers.get("x-yubi-token", "").strip()


async def require_sensitive_auth(request: Request) -> None:
    """Protect config/secret endpoints when a token is configured or binding is non-loopback."""
    expected = web_token()
    if not expected:
        if is_loopback_host(bound_host()):
            return
        raise HTTPException(
            status_code=401,
            detail=f"未授权：非回环监听必须设置 {YUBI_WEB_TOKEN_ENV} 并提供 Bearer token 或 X-Yubi-Token",
            headers={"WWW-Authenticate": "Bearer"},
        )
    supplied = _extract_bearer_token(request)
    if not supplied or not hmac.compare_digest(supplied, expected):
        raise HTTPException(
            status_code=401,
            detail="未授权：需要有效的 Authorization: Bearer <token> 或 X-Yubi-Token",
            headers={"WWW-Authenticate": "Bearer"},
        )

# --------------------------------------------------------------------------- #
# model registry
# --------------------------------------------------------------------------- #

COHERE_DIR = MODELS_DIR / "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01"
WHISPER_DIR = MODELS_DIR / "sherpa-onnx-whisper-turbo"
#: Qwen3-ASR ships as several community/official exports; the 1.7B int8 is preferred
QWEN_DIRS = [
    MODELS_DIR / "sherpa-onnx-qwen3-asr-1.7B-int8",
    MODELS_DIR / "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
]

#: languages the Cohere encoder was trained on (it REQUIRES an explicit code)
COHERE_LANGS = ["fr", "en", "zh", "de", "es", "it", "pt", "nl", "pl", "el", "ja", "ko", "vi", "ar"]
#: languages offered in the UI for the other models
LANGUAGE_CHOICES = COHERE_LANGS

MODELS: Dict[str, Dict[str, Any]] = {
    "cohere-2b": {
        "id": "cohere-2b",
        "label": "Cohere Transcribe 2B INT8",
        "short": "Cohere 2B",
        "kind": "cohere",
        "dir": COHERE_DIR,
        "files": {
            "encoder": "encoder.int8.onnx",
            "decoder": "decoder.int8.onnx",
            "tokens": "tokens.txt",
            "extra": ["encoder.int8.onnx.data"],
        },
        "approx": "~2.7 GB",
        "note": "14 语种 · 最强法语 · 必须指定语言",
        "language_lock_supported": True,
    },
    "whisper-turbo": {
        "id": "whisper-turbo",
        "label": "Whisper Large-v3-Turbo INT8",
        "short": "Whisper Turbo",
        "kind": "whisper",
        "dir": WHISPER_DIR,
        "files": {
            "encoder": "turbo-encoder.int8.onnx",
            "decoder": "turbo-decoder.int8.onnx",
            "tokens": "turbo-tokens.txt",
        },
        "approx": "~1.1 GB",
        "note": "99 语种 · 稳健 · 可自动检测",
        "language_lock_supported": True,
    },
    "parakeet-0.6b": {
        "id": "parakeet-0.6b",
        "label": "NeMo Parakeet TDT 0.6B v3 INT8",
        "short": "Parakeet 0.6B",
        "kind": "parakeet",
        "dir": MODEL_DIR,
        "files": {
            "encoder": "encoder.int8.onnx",
            "decoder": "decoder.int8.onnx",
            "joiner": "joiner.int8.onnx",
            "tokens": "tokens.txt",
        },
        "approx": "~0.65 GB",
        "note": "25 语种自动检测 · 极速轻量 · 不支持锁定",
        "language_lock_supported": False,
        "prompt_support": "partial",  # hotwords_file + modified_beam_search (probed at load)
    },
    "qwen3-asr-1.7b": {
        "id": "qwen3-asr-1.7b",
        "label": "Qwen3-ASR 1.7B INT8",
        "short": "Qwen3-ASR",
        "kind": "qwen",
        "dir": QWEN_DIRS[0],
        "dir_candidates": QWEN_DIRS,
        "files": {
            "conv_frontend": "conv_frontend.onnx",
            "encoder": "encoder.int8.onnx",
            "decoder": "decoder.int8.onnx",
            "tokenizer": "tokenizer",
        },
        "approx": "~2.4 GB",
        "note": "本地提示词（hotwords，per-stream 即时生效）· 语言自动检测（无语言参数）",
        "language_lock_supported": False,
        "prompt_support": "full",
    },
}
DEFAULT_MODEL_ID = "cohere-2b"

#: prompt support advertised per model kind
PROMPT_SUPPORT = {
    "qwen": "full",  # hotwords per stream (instant) — see Engine.USE_STREAM_HOTWORDS
    "parakeet": "partial",  # hotwords_file + modified_beam_search
    "cohere": "none",  # local model has no prompt input — cloud translate only
    "whisper": "none",
}


def spec_dir(spec: Dict[str, Any]) -> Path:
    """Resolve the model directory, honouring the candidate list (1.7B before 0.6B)."""
    for cand in spec.get("dir_candidates") or [spec["dir"]]:
        ok = True
        for key, name in spec["files"].items():
            if key == "extra":
                continue
            if not (cand / name).exists():
                ok = False
                break
        if ok:
            return cand
    return (spec.get("dir_candidates") or [spec["dir"]])[-1]


def model_variant(spec: Dict[str, Any]) -> str:
    """'1.7B' / '0.6B' for Qwen (shown in the UI so a fallback is never silent)."""
    d = spec_dir(spec)
    for tag in ("1.7B", "0.6B", "1_7B", "0_6B"):
        if tag in d.name:
            return tag.replace("_", ".")
    return ""


def model_available(model_id: str) -> bool:
    spec = MODELS.get(model_id)
    if not spec:
        return False
    d = spec_dir(spec)
    for key, name in spec["files"].items():
        if key == "extra":
            continue
        if not (d / name).exists():
            return False
    return True


def hotwords_from_prompt(prompt: str, limit: int = 60) -> str:
    """Turn the free-text conversation prompt into a comma separated hotword list.

    Kept: short Latin-script chunks (<= 40 chars, <= 4 words) taken from any line,
    comma or colon separated fragment. Dropped: Chinese instruction text (the
    prompt itself is often written in Chinese) and long sentences — ASR hotword
    lists want bare terms, not prose.
    """
    if not prompt or not prompt.strip():
        return ""
    chunks: List[str] = []
    text = prompt
    for sep in ("；", ";", "，", ",", "：", ":", "\n", "\t"):
        text = text.replace(sep, "\n")
    for raw in text.splitlines():
        item = raw.strip(" \t-*·•\"'«»()[]")
        if not item or len(item) > 40:
            continue
        if any("\u4e00" <= ch <= "\u9fff" for ch in item):
            continue  # Chinese prose is an instruction, not a term
        if len(item.split()) > 4:
            continue
        if len(item) < 2:
            continue
        if item not in chunks:
            chunks.append(item)
    return ",".join(chunks[:limit])

# --------------------------------------------------------------------------- #
# configuration
# --------------------------------------------------------------------------- #


@dataclass
class Config:
    model_id: str = DEFAULT_MODEL_ID
    language_lock: bool = True
    language: str = "fr"
    num_threads: int = 4
    enable_rolling_preview: bool = True
    preview_interval_ms: int = 500
    min_preview_sec: float = 0.5
    vad_threshold: float = 0.5
    vad_min_silence_duration: float = 0.4
    vad_min_speech_duration: float = 0.25
    vad_max_speech_duration: float = 15.0
    # -- prompt & cloud translation ----------------------------------------
    context_prompt: str = ""
    auto_translate: bool = False
    target_lang: str = "zh"
    gemini_model: str = "gemini-2.5-flash"
    context_sentences: int = 4
    proxy_url: str = ""

    def sanitized(self) -> "Config":
        c = Config(**asdict(self))
        c.model_id = c.model_id if c.model_id in MODELS else DEFAULT_MODEL_ID
        c.language = str(c.language or "fr").strip().lower()
        if c.language not in LANGUAGE_CHOICES:
            c.language = "fr"
        c.language_lock = bool(c.language_lock)
        c.num_threads = min((1, 2, 4, 6, 8), key=lambda x: abs(x - int(c.num_threads)))
        c.preview_interval_ms = int(max(200, min(1500, c.preview_interval_ms)))
        c.min_preview_sec = float(max(0.1, min(5.0, c.min_preview_sec)))
        c.vad_threshold = float(max(0.1, min(0.9, c.vad_threshold)))
        c.vad_min_silence_duration = float(max(0.2, min(1.5, c.vad_min_silence_duration)))
        c.vad_min_speech_duration = float(max(0.1, min(1.0, c.vad_min_speech_duration)))
        c.vad_max_speech_duration = float(max(5.0, min(25.0, c.vad_max_speech_duration)))
        c.enable_rolling_preview = bool(c.enable_rolling_preview)
        c.context_prompt = str(c.context_prompt or "")[:4000]
        c.auto_translate = bool(c.auto_translate)
        c.target_lang = str(c.target_lang or "zh").strip().lower()
        if c.target_lang not in gemini.TARGET_CHOICES:
            c.target_lang = "zh"
        c.gemini_model = str(c.gemini_model or gemini.DEFAULT_MODEL).strip()[:60] or gemini.DEFAULT_MODEL
        c.context_sentences = int(max(0, min(10, int(c.context_sentences))))
        c.proxy_url = str(c.proxy_url or "").strip()[:200]
        return c


STATE = {
    "cfg": Config(),
    "peak_mb": 0.0,
    "started_at": time.time(),
}


# --------------------------------------------------------------------------- #
# engine
# --------------------------------------------------------------------------- #


def effective_language(cfg: Config) -> tuple[str, str]:
    """(language passed to the model, human note). Empty string means auto-detect."""
    spec = MODELS[cfg.model_id]
    kind = spec["kind"]
    if kind == "cohere":
        return cfg.language, f"Cohere 原生要求指定语言，当前已强制锁定为 {cfg.language}"
    if kind == "whisper":
        if cfg.language_lock:
            return cfg.language, f"Whisper 已锁定输出语言为 {cfg.language}"
        return "", "Whisper 未锁定语言，按音频自动检测"
    return "", "Parakeet v3 原生不支持锁定语言（自动检测 25 种欧语）"


class Engine:
    """Owns the recognizer; inference, rebuilds and model swaps are serialized."""

    #: verified on sherpa-onnx 2.0.3 + Whisper-turbo / Cohere-2B:
    #: `stream.set_option("language", "xx")` overrides the build-time language
    #: (fr-built model forced to "en" really produced English text), so a language
    #: switch needs no recognizer rebuild.
    USE_STREAM_LANGUAGE_OPTION = True

    #: verified on sherpa-onnx 2.0.3 + Qwen3-ASR: `stream.set_option("hotwords", "a,b")`
    #: changes the decode result (baseline 2/5 terms -> 3/5 terms on french_terms.wav),
    #: so editing the prompt is instant for qwen. Parakeet bakes hotwords_file into
    #: the nemo transducer at build time, so there a prompt edit rebuilds the model.
    USE_STREAM_HOTWORDS = True

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._rec = None
        self.model_id: Optional[str] = None
        self.num_threads = 0
        self.language = ""
        self.hotwords = ""
        self.hotword_note = ""
        self.model_state = "idle"  # idle | loading | ready | error
        self.load_error: Optional[str] = None
        self.load_ms = 0.0
        self.rebuilds = 0
        self.inferences = 0
        self.last_switch_reason = ""
        self.hotwords_file: Optional[Path] = None

    # -- lifecycle ---------------------------------------------------------
    @property
    def spec(self) -> Dict[str, Any]:
        return MODELS.get(self.model_id or DEFAULT_MODEL_ID, MODELS[DEFAULT_MODEL_ID])

    def _build(self, model_id: str, num_threads: int, language: str, hotwords: str = ""):
        spec = MODELS[model_id]
        d: Path = spec_dir(spec)
        f: Dict[str, str] = spec["files"]
        if spec["kind"] == "cohere":
            return sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(
                encoder=str(d / f["encoder"]),
                decoder=str(d / f["decoder"]),
                tokens=str(d / f["tokens"]),
                num_threads=num_threads,
                language=language or "fr",  # Cohere requires an explicit code at build time
                use_punct=True,
                use_itn=True,
                provider="cpu",
            )
        if spec["kind"] == "whisper":
            return sherpa_onnx.OfflineRecognizer.from_whisper(
                encoder=str(d / f["encoder"]),
                decoder=str(d / f["decoder"]),
                tokens=str(d / f["tokens"]),
                language="",  # auto at build time; the per-stream option decides
                task="transcribe",
                num_threads=num_threads,
                provider="cpu",
            )
        if spec["kind"] == "qwen":
            # Qwen3-ASR takes the term list at BUILD time (no per-stream option),
            # so editing the prompt rebuilds this recognizer.
            return sherpa_onnx.OfflineRecognizer.from_qwen3_asr(
                conv_frontend=str(d / f["conv_frontend"]),
                encoder=str(d / f["encoder"]),
                decoder=str(d / f["decoder"]),
                tokenizer=str(d / f["tokenizer"]),
                num_threads=num_threads,
                hotwords=hotwords,
            )
        if hotwords:
            # NeMo transducer + modified_beam_search can carry a hotword list
            return sherpa_onnx.OfflineRecognizer.from_transducer(
                encoder=str(d / f["encoder"]),
                decoder=str(d / f["decoder"]),
                joiner=str(d / f["joiner"]),
                tokens=str(d / f["tokens"]),
                num_threads=num_threads,
                sample_rate=SAMPLE_RATE,
                feature_dim=80,
                decoding_method="modified_beam_search",
                max_active_paths=4,
                hotwords_file=str(self._write_hotwords_file(hotwords)),
                hotwords_score=1.5,
                modeling_unit="bpe",
                bpe_vocab=str(d / f["tokens"]),
                model_type="nemo_transducer",
                provider="cpu",
            )
        return sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=str(d / f["encoder"]),
            decoder=str(d / f["decoder"]),
            joiner=str(d / f["joiner"]),
            tokens=str(d / f["tokens"]),
            num_threads=num_threads,
            sample_rate=SAMPLE_RATE,
            feature_dim=80,
            decoding_method="greedy_search",
            model_type="nemo_transducer",
            provider="cpu",
        )

    def _write_hotwords_file(self, hotwords: str) -> Path:
        path = BASE_DIR / "config" / "parakeet_hotwords.txt"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("\n".join(h.strip() for h in hotwords.split(",") if h.strip()), encoding="utf-8")
        self.hotwords_file = path
        return path

    def ensure(self, cfg: Config) -> bool:
        """Blocking model (re)load — call from a worker thread, never the event loop."""
        language, _note = effective_language(cfg)
        threads = int(cfg.num_threads)
        spec = MODELS[cfg.model_id]
        kind = spec["kind"]
        prompt_support = PROMPT_SUPPORT.get(kind, "none")
        hotwords = hotwords_from_prompt(cfg.context_prompt) if prompt_support != "none" else ""
        with self._lock:
            # qwen3-asr accepts `set_option("hotwords", ...)` per stream, so a prompt
            # edit needs no rebuild there; parakeet bakes hotwords into the recognizer.
            stream_hw = kind == "qwen" and self.USE_STREAM_HOTWORDS
            same_shape = (
                self._rec is not None
                and cfg.model_id == self.model_id
                and threads == self.num_threads
                and (stream_hw or hotwords == self.hotwords)
            )
            if same_shape:
                # language-only change: per-stream set_option makes it instant
                if language != self.language:
                    self.language = language
                    print(f"[engine] language -> {language or 'auto'} (per-stream option)", flush=True)
                if stream_hw and hotwords != self.hotwords:
                    self.hotwords = hotwords
                    self.hotword_note = (
                        f"已注入 {len(hotwords.split(','))} 个热词（per-stream，无需重载）"
                        if hotwords
                        else "未使用热词"
                    )
                    print(f"[engine] hotwords -> {len(hotwords.split(',')) if hotwords else 0} term(s) "
                          f"(per-stream option)", flush=True)
                # apply_config() optimistically marks us "loading"; nothing was rebuilt
                self.model_state = "ready"
                return True
        self.model_state = "loading"
        self.model_id = cfg.model_id
        self.num_threads = threads
        self.language = language
        self.hotwords = hotwords
        self.load_error = None
        self.last_switch_reason = (
            f"{cfg.model_id} threads={threads} lang={language or 'auto'} hotwords={len(hotwords.split(',')) if hotwords else 0}"
        )
        t0 = time.perf_counter()
        # free the previous recognizer BEFORE building: two big models must not coexist
        with self._lock:
            if self._rec is not None:
                self._rec = None
                gc.collect()
        try:
            try:
                rec = self._build(
                    cfg.model_id, threads, language, "" if (kind == "qwen" and self.USE_STREAM_HOTWORDS) else hotwords
                )
                self.hotword_note = (
                    f"已注入 {len(hotwords.split(','))} 个热词（per-stream，改提示词即时生效）"
                    if hotwords
                    else "未使用热词"
                )
            except Exception as exc:  # noqa: BLE001
                if not hotwords or kind != "parakeet":
                    raise
                # hotwords_file path unsupported for nemo_transducer → degrade loudly
                self.hotword_note = f"热词不可用（{type(exc).__name__}），已回退 greedy_search：{exc}"
                rec = self._build(cfg.model_id, threads, language, "")
            with self._lock:
                self._rec = rec
            self.load_ms = (time.perf_counter() - t0) * 1000
            self.model_state = "ready"
            self.rebuilds += 1
            print(f"[engine] ready {self.last_switch_reason} in {self.load_ms:.0f} ms", flush=True)
            return True
        except Exception as exc:  # noqa: BLE001
            with self._lock:
                self._rec = None
            self.load_error = f"{type(exc).__name__}: {exc}"
            self.model_state = "error"
            self.load_ms = (time.perf_counter() - t0) * 1000
            print(f"[engine] load failed {self.last_switch_reason}: {self.load_error}", flush=True)
            return False

    @property
    def ready(self) -> bool:
        return self._rec is not None

    def status(self) -> Dict[str, Any]:
        spec = self.spec
        variant = model_variant(spec)
        label = spec["label"].replace("1.7B", variant) if variant and variant != "1.7B" else spec["label"]
        return {
            "model_id": self.model_id or DEFAULT_MODEL_ID,
            "model_state": self.model_state,
            "label": label,
            "variant": variant,
            "kind": spec["kind"],
            "loaded": self._rec is not None,
            "num_threads": self.num_threads,
            "language": self.language,
            "language_lock_supported": bool(spec["language_lock_supported"]),
            "prompt_support": PROMPT_SUPPORT.get(spec["kind"], "none"),
            "hotwords": self.hotwords,
            "hotword_note": self.hotword_note,
            "load_ms": round(self.load_ms, 1),
            "load_error": self.load_error,
            "rebuilds": self.rebuilds,
            "inferences": self.inferences,
            "last_switch": self.last_switch_reason,
        }

    # -- inference ---------------------------------------------------------
    def transcribe(self, samples: np.ndarray) -> Dict[str, Any]:
        t0 = time.perf_counter()
        with self._lock:
            rec = self._rec
            if rec is None:
                return {"text": "", "ms": 0.0, "skipped": True}
            stream = rec.create_stream()
            if self.USE_STREAM_LANGUAGE_OPTION and self.language:
                try:
                    stream.set_option("language", self.language)
                except Exception:  # noqa: BLE001
                    pass
            if self.USE_STREAM_HOTWORDS and self.model_id == "qwen3-asr-1.7b" and self.hotwords:
                try:
                    stream.set_option("hotwords", self.hotwords)
                except Exception:  # noqa: BLE001
                    pass
            stream.accept_waveform(SAMPLE_RATE, samples)
            rec.decode_stream(stream)
            result = stream.result
            text = getattr(result, "text", None)
            if text is None:
                text = str(result)
        self.inferences += 1
        ms = (time.perf_counter() - t0) * 1000
        return {"text": (text or "").strip(), "ms": ms, "skipped": False}


ENGINE = Engine()


#: live websocket sessions, so a model swap can be announced to every tab
SESSIONS: "set[Session]" = set()


async def broadcast(payload: Dict[str, Any]) -> None:
    for s in list(SESSIONS):
        try:
            await s.send_json(payload)
        except Exception:  # noqa: BLE001
            pass


def model_state_payload() -> Dict[str, Any]:
    st = ENGINE.status()
    stats = mem_stats()
    # `language` here becomes the structured block so every WS push has one shape
    code = st.pop("language", "")
    return {
        "type": "model_state",
        **st,
        "language_code": code,
        "language": language_payload(),
        "rss_mb": stats["rss_mb"],
        "peak_mb": stats["peak_mb"],
    }


def make_vad(cfg: Config):
    vad_cfg = sherpa_onnx.VadModelConfig()
    vad_cfg.silero_vad.model = str(VAD_PATH)
    vad_cfg.silero_vad.threshold = cfg.vad_threshold
    vad_cfg.silero_vad.min_silence_duration = cfg.vad_min_silence_duration
    vad_cfg.silero_vad.min_speech_duration = cfg.vad_min_speech_duration
    vad_cfg.silero_vad.max_speech_duration = cfg.vad_max_speech_duration
    vad_cfg.sample_rate = SAMPLE_RATE
    vad_cfg.num_threads = 1
    vad_cfg.provider = "cpu"
    return sherpa_onnx.VoiceActivityDetector(vad_cfg, buffer_size_in_seconds=60)


def pcm16_to_f32(pcm: bytes) -> np.ndarray:
    return np.frombuffer(pcm, dtype=np.int16).astype(np.float32) / 32768.0


def resample_linear(x: np.ndarray, sr_in: int, sr_out: int = SAMPLE_RATE) -> np.ndarray:
    if sr_in == sr_out or x.size == 0:
        return x.astype(np.float32, copy=False)
    n_out = int(round(x.size * sr_out / sr_in))
    if n_out <= 0:
        return np.zeros(0, dtype=np.float32)
    idx = np.linspace(0, x.size - 1, n_out, dtype=np.float64)
    return np.interp(idx, np.arange(x.size, dtype=np.float64), x.astype(np.float64)).astype(np.float32)


# --------------------------------------------------------------------------- #
# memory stats
# --------------------------------------------------------------------------- #


def mem_stats() -> Dict[str, float]:
    p = psutil.Process()
    mi = p.memory_info()
    rss = mi.rss / 1e6
    peak = getattr(mi, "peak_wset", None)
    peak_mb = peak / 1e6 if peak else rss
    STATE["peak_mb"] = max(STATE["peak_mb"], rss, peak_mb)
    return {"rss_mb": round(rss, 1), "peak_mb": round(STATE["peak_mb"], 1)}


# --------------------------------------------------------------------------- #
# WASAPI loopback (optional)
# --------------------------------------------------------------------------- #

try:  # pragma: no cover - optional dependency
    from app import wasapi as wasapi_mod

    WASAPI_AVAILABLE, WASAPI_ERROR = wasapi_mod.available()
except Exception as exc:  # noqa: BLE001
    wasapi_mod = None
    WASAPI_AVAILABLE, WASAPI_ERROR = False, f"{type(exc).__name__}: {exc}"


# --------------------------------------------------------------------------- #
# session
# --------------------------------------------------------------------------- #


class Session:
    def __init__(self, ws: WebSocket) -> None:
        self.ws = ws
        self.cfg: Config = STATE["cfg"]
        self.cfg_version = id(self.cfg)
        self.vad = make_vad(self.cfg)
        self.buf = bytearray()
        self.seg_start_sample = 0
        self.sample_count = 0
        self.vad_offset = 0
        self.speaking = False
        self.preview_busy = False
        self.final_busy = False
        self.closed = False
        self._send_lock = asyncio.Lock()
        self._tasks: List[asyncio.Task] = []
        self.capture = None
        self._pcm_queue: "queue.Queue[bytes]" = queue.Queue(maxsize=200)
        self.last_ms = 0.0
        self.last_rtf = 0.0
        self.first_audio_ts: Optional[float] = None
        #: (source, translation) pairs used as translation context
        self.recent: List[Dict[str, str]] = []
        self.final_seq = 0
        self.translation_tasks: Dict[str, asyncio.Task] = {}
        SESSIONS.add(self)

    # -- transport ---------------------------------------------------------
    async def send_json(self, payload: Dict[str, Any]) -> None:
        if self.closed:
            return
        async with self._send_lock:
            try:
                await self.ws.send_text(json.dumps(payload, ensure_ascii=False))
            except Exception:  # noqa: BLE001
                self.closed = True

    async def heartbeat(self) -> None:
        while not self.closed:
            await asyncio.sleep(2.0)
            stats = mem_stats()
            await self.send_json(
                {
                    "type": "status",
                    "rss_mb": stats["rss_mb"],
                    "peak_mb": stats["peak_mb"],
                    "num_threads": ENGINE.num_threads,
                    "inferences": ENGINE.inferences,
                    "model_id": ENGINE.model_id or STATE["cfg"].model_id,
                    "model_state": ENGINE.model_state,
                    "language": ENGINE.language,
                    "load_ms": round(ENGINE.load_ms, 1),
                    "load_error": ENGINE.load_error,
                }
            )

    # -- vad / audio -------------------------------------------------------
    def rebuild_vad(self) -> None:
        self.vad = make_vad(self.cfg)
        self.vad_offset = self.sample_count
        self.buf.clear()

    async def feed(self, pcm: bytes) -> None:
        if self.cfg_version != id(self.cfg):
            self.cfg = STATE["cfg"]
            self.cfg_version = id(self.cfg)
            self.rebuild_vad()
        if self.first_audio_ts is None:
            self.first_audio_ts = time.time()

        f32 = pcm16_to_f32(pcm)
        self.vad.accept_waveform(f32)
        self.sample_count += f32.size

        speaking = self.vad.is_speech_detected()
        if speaking:
            if not self.buf:
                self.seg_start_sample = self.sample_count - f32.size
            self.buf.extend(pcm)
        if speaking != self.speaking:
            self.speaking = speaking
            await self.send_json({"type": "vad", "speaking": speaking})

        await self.drain_segments()

    async def drain_segments(self) -> None:
        while not self.vad.empty():
            # sherpa-onnx >= 2.0: pop() is void and releases the segment's audio buffer,
            # so the samples must be COPIED (np.array, not np.asarray) before pop().
            seg = self.vad.front
            if seg is None:
                self.vad.pop()
                continue
            samples = np.array(seg.samples, dtype=np.float32)
            start = self.vad_offset + int(seg.start)
            self.vad.pop()
            if samples.size == 0:
                continue
            self.buf.clear()
            await self.finalize(samples, start, start + samples.size)

    async def finalize(self, samples: np.ndarray, start_sample: int, end_sample: int) -> None:
        if not ENGINE.ready:
            self.buf.clear()
            return
        self.final_busy = True
        try:
            res = await asyncio.to_thread(ENGINE.transcribe, samples)
            if res.get("skipped"):
                self.buf.clear()
                return
            dur = samples.size / SAMPLE_RATE
            ms = res["ms"]
            self.last_ms, self.last_rtf = ms, ms / 1000.0 / dur if dur > 0 else 0.0
            stats = mem_stats()
            self.final_seq += 1
            fid = f"f{self.final_seq}"
            text = res["text"]
            await self.send_json(
                {
                    "type": "final",
                    "id": fid,
                    "text": text,
                    "model_id": ENGINE.model_id or STATE["cfg"].model_id,
                    "language": ENGINE.language or "auto",
                    "start": round(start_sample / SAMPLE_RATE, 3),
                    "end": round(end_sample / SAMPLE_RATE, 3),
                    "dur": round(dur, 3),
                    "ms": round(ms, 1),
                    "rtf": round(self.last_rtf, 4),
                    "audio_sec": round(self.sample_count / SAMPLE_RATE, 2),
                    "auto_translate": bool(self.cfg.auto_translate),
                    **stats,
                }
            )
            if text.strip():
                self.recent.append({"source": text, "translation": ""})
                self.recent = self.recent[-20:]
            if self.cfg.auto_translate and text.strip():
                # fire & forget: the recognizer thread must never wait on the cloud
                self.spawn_translation(fid, text)
        except Exception as exc:  # noqa: BLE001
            await self.send_json({"type": "error", "message": f"final: {exc}"})
        finally:
            self.final_busy = False

    # -- cloud translation -------------------------------------------------
    def spawn_translation(self, fid: str, text: str) -> None:
        task = self.translation_tasks.get(fid)
        if task and not task.done():
            return
        self.translation_tasks[fid] = asyncio.create_task(self.translate_item(fid, text))

    async def translate_item(self, fid: str, text: str, manual: bool = False) -> Dict[str, Any]:
        cfg = self.cfg
        n = int(cfg.context_sentences)
        history = [h for h in self.recent[-n:] if h.get("source")] if n > 0 else []
        # the utterance being translated must not appear in its own history
        history = [h for h in history if h.get("source", "").strip() != text.strip() or h.get("translation")]
        await self.send_json({"type": "translation_pending", "id": fid, "manual": manual})
        t0 = time.perf_counter()
        result = await asyncio.to_thread(
            gemini.translate,
            text,
            cfg.target_lang,
            cfg.context_prompt,
            history,
            cfg.gemini_model,
            cfg.proxy_url,
        )
        payload = {
            "type": "translation",
            "id": fid,
            "source": text,
            "ok": bool(result.get("ok")),
            "corrected_source": result.get("corrected_source", ""),
            "translation": result.get("translation", ""),
            "error": result.get("error", ""),
            "ms": result.get("ms", round((time.perf_counter() - t0) * 1000, 1)),
            "model": result.get("model", cfg.gemini_model),
            "target": cfg.target_lang,
            "proxy": result.get("proxy", ""),
            "manual": manual,
            "changed": bool(
                result.get("ok")
                and result.get("corrected_source", "").strip()
                and result.get("corrected_source", "").strip() != text.strip()
            ),
        }
        if payload["ok"] and payload["translation"]:
            for item in self.recent:
                if item.get("source", "").strip() == text.strip() and not item.get("translation"):
                    item["translation"] = payload["translation"]
                    break
        await self.send_json(payload)
        return payload

    async def flush(self, manual: bool = True) -> None:
        try:
            self.vad.flush()
        except Exception:  # noqa: BLE001
            pass
        await self.drain_segments()
        leftover = len(self.buf) // BYTES_PER_SAMPLE
        if manual and leftover >= int(0.2 * SAMPLE_RATE):
            pcm = bytes(self.buf)
            self.buf.clear()
            samples = pcm16_to_f32(pcm)
            start = self.sample_count - leftover
            await self.finalize(samples, start, self.sample_count)
        elif leftover:
            self.buf.clear()

    # -- rolling preview ---------------------------------------------------
    async def preview_loop(self) -> None:
        while not self.closed:
            self.cfg = STATE["cfg"]
            await asyncio.sleep(self.cfg.preview_interval_ms / 1000.0)
            if self.closed or not ENGINE.ready:
                continue
            if not self.cfg.enable_rolling_preview or self.preview_busy or self.final_busy:
                continue
            if not self.vad.is_speech_detected():
                continue
            n = len(self.buf) // BYTES_PER_SAMPLE
            if n < int(self.cfg.min_preview_sec * SAMPLE_RATE):
                continue
            pcm = bytes(self.buf)
            self.preview_busy = True
            try:
                res = await asyncio.to_thread(ENGINE.transcribe, pcm16_to_f32(pcm))
                if self.closed:
                    return
                if res.get("skipped"):
                    continue
                dur = n / SAMPLE_RATE
                ms = res["ms"]
                self.last_ms, self.last_rtf = ms, ms / 1000.0 / dur if dur > 0 else 0.0
                await self.send_json(
                    {
                        "type": "partial",
                        "text": res["text"],
                        "model_id": ENGINE.model_id or STATE["cfg"].model_id,
                        "language": ENGINE.language or "auto",
                        "ms": round(ms, 1),
                        "audio_sec": round(dur, 2),
                        "rtf": round(self.last_rtf, 4),
                    }
                )
            except Exception as exc:  # noqa: BLE001
                await self.send_json({"type": "error", "message": f"preview: {exc}"})
            finally:
                self.preview_busy = False

    # -- wasapi capture ----------------------------------------------------
    async def start_wasapi(self, device_index: int) -> None:
        if not (WASAPI_AVAILABLE and wasapi_mod):
            await self.send_json({"type": "error", "message": "WASAPI 不可用"})
            return
        await self.stop_wasapi()
        loop = asyncio.get_running_loop()

        def on_pcm(data: bytes) -> None:
            try:
                self._pcm_queue.put_nowait(data)
            except queue.Full:
                pass

        try:
            self.capture = wasapi_mod.LoopbackCapture(device_index, on_pcm)
            self.capture.start()
        except Exception as exc:  # noqa: BLE001
            await self.send_json({"type": "error", "message": f"WASAPI 启动失败: {exc}"})
            return
        await self.send_json({"type": "wasapi", "state": "running", "device": device_index})

        async def pump() -> None:
            while self.capture is not None and not self.closed:
                try:
                    chunk = await asyncio.to_thread(self._pcm_queue.get, True, 0.5)
                except queue.Empty:
                    continue
                await self.feed(chunk)

        self._tasks.append(asyncio.create_task(pump()))

    async def stop_wasapi(self) -> None:
        if self.capture is not None:
            try:
                self.capture.stop()
            except Exception:  # noqa: BLE001
                pass
            self.capture = None
            await self.send_json({"type": "wasapi", "state": "stopped"})

    async def close(self) -> None:
        self.closed = True
        SESSIONS.discard(self)
        await self.stop_wasapi()
        for t in list(self.translation_tasks.values()):
            t.cancel()
        self.translation_tasks.clear()
        for t in self._tasks:
            t.cancel()
        self._tasks.clear()


# --------------------------------------------------------------------------- #
# app
# --------------------------------------------------------------------------- #

app = FastAPI(title="Parakeet FR Workbench")
if STATIC_DIR.exists():
    app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")


def models_payload() -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    for mid, spec in MODELS.items():
        variant = model_variant(spec)
        label = spec["label"].replace("1.7B", variant) if variant and variant != "1.7B" else spec["label"]
        out.append(
            {
                "id": mid,
                "label": label,
                "short": spec["short"],
                "approx": spec["approx"],
                "note": spec["note"],
                "variant": variant,
                "available": model_available(mid),
                "language_lock_supported": bool(spec["language_lock_supported"]),
                "prompt_support": PROMPT_SUPPORT.get(spec["kind"], "none"),
                "active": (ENGINE.model_id or STATE["cfg"].model_id) == mid,
            }
        )
    return out


def translate_payload() -> Dict[str, Any]:
    cfg = STATE["cfg"]
    key = gemini.key_status()
    proxy, proxy_src = gemini.resolve_proxy(cfg.proxy_url)
    return {
        "auto": bool(cfg.auto_translate),
        "target_lang": cfg.target_lang,
        "target_choices": gemini.TARGET_CHOICES,
        "model": cfg.gemini_model,
        "model_choices": gemini.MODEL_CHOICES,
        "context_sentences": cfg.context_sentences,
        "proxy_url": cfg.proxy_url,
        "effective_proxy": proxy,
        "proxy_source": proxy_src,
        "key": key,
        "api_base": gemini.api_root(),
    }


def language_payload() -> Dict[str, Any]:
    cfg = STATE["cfg"]
    lang, note = effective_language(cfg)
    return {
        "lock": bool(cfg.language_lock),
        "language": cfg.language,
        "effective": lang or "auto",
        "note": note,
        "lock_supported": bool(MODELS[cfg.model_id]["language_lock_supported"]),
        "supported": LANGUAGE_CHOICES,
    }


PROMPT_NOTES = {
    "full": "当前模型（Qwen3-ASR）可用提示词：术语会作为 hotwords 参与本地解码，改动需重建模型。",
    "partial": "当前模型（Parakeet）尝试用 hotwords_file + modified_beam_search；若底层不支持会自动回退。",
    "none": "当前模型本地不支持提示词，提示词仅用于云端纠错与翻译。",
}


def prompt_payload() -> Dict[str, Any]:
    cfg = STATE["cfg"]
    kind = MODELS[cfg.model_id]["kind"]
    support = PROMPT_SUPPORT.get(kind, "none")
    return {
        "text": cfg.context_prompt,
        "support": support,
        "note": PROMPT_NOTES[support],
        "model_id": cfg.model_id,
        "hotwords": ENGINE.hotwords,
        "hotwords_count": len([h for h in ENGINE.hotwords.split(",") if h]) if ENGINE.hotwords else 0,
        "hotword_note": ENGINE.hotword_note,
    }


async def apply_config(patch: Dict[str, Any]) -> Dict[str, Any]:
    """Merge a config patch, rebuild the engine on a worker thread, notify every tab."""
    cfg = STATE["cfg"]
    for f in fields(Config):
        if f.name in patch:
            setattr(cfg, f.name, patch[f.name])
    STATE["cfg"] = cfg.sanitized()
    # announce "loading" before the (possibly long) rebuild starts
    ENGINE.model_state = "loading"
    await broadcast(model_state_payload())
    ok = await asyncio.to_thread(ENGINE.ensure, STATE["cfg"])
    payload = model_state_payload()
    payload["ok"] = ok
    await broadcast(payload)
    return payload


async def warmup() -> None:
    ENGINE.model_state = "loading"
    await broadcast(model_state_payload())
    await asyncio.to_thread(ENGINE.ensure, STATE["cfg"])
    await broadcast(model_state_payload())


@app.on_event("startup")
async def _startup() -> None:
    if not is_loopback_host(bound_host()) and not web_token():
        raise RuntimeError(
            f"拒绝启动：绑定非回环地址 {bound_host()!r} 时必须设置环境变量 {YUBI_WEB_TOKEN_ENV}"
        )
    asyncio.create_task(warmup())


@app.get("/")
async def index():
    return FileResponse(str(STATIC_DIR / "index.html"))


@app.get("/api/status")
async def api_status():
    sample = {"name": "french_demo.wav", "exists": SAMPLE_WAV.exists(), "url": "/api/sample/french_demo.wav"}
    if SAMPLE_WAV.exists():
        try:
            with wave.open(str(SAMPLE_WAV), "rb") as w:
                sample.update(
                    duration=round(w.getnframes() / w.getframerate(), 2),
                    sample_rate=w.getframerate(),
                    channels=w.getnchannels(),
                    frames=w.getnframes(),
                )
        except Exception:  # noqa: BLE001
            pass
    stats = mem_stats()
    devices: List[Dict[str, Any]] = []
    if WASAPI_AVAILABLE and wasapi_mod:
        try:
            devices = wasapi_mod.list_loopback_devices()
        except Exception:  # noqa: BLE001
            devices = []
    return {
        "ok": True,
        "model": ENGINE.status(),
        "models": models_payload(),
        "language": language_payload(),
        "translate": translate_payload(),
        "prompt": prompt_payload(),
        "config": asdict(STATE["cfg"]),
        "rss_mb": stats["rss_mb"],
        "peak_mb": stats["peak_mb"],
        "wasapi": {"available": WASAPI_AVAILABLE, "error": WASAPI_ERROR, "devices": devices},
        "sample": sample,
        "uptime_sec": round(time.time() - STATE["started_at"], 1),
    }


@app.get("/api/config")
async def api_get_config(_: None = Depends(require_sensitive_auth)):
    return {
        "ok": True,
        "config": asdict(STATE["cfg"]),
        "models": models_payload(),
        "language": language_payload(),
    }


@app.post("/api/config")
async def api_set_config(payload: Dict[str, Any], _: None = Depends(require_sensitive_auth)):
    model = await apply_config(payload)
    return {"ok": True, "config": asdict(STATE["cfg"]), "model": model, "language": language_payload()}


@app.get("/api/sample/french_demo.wav")
async def api_sample():
    if not SAMPLE_WAV.exists():
        return JSONResponse({"ok": False, "error": "sample missing"}, status_code=404)
    return FileResponse(str(SAMPLE_WAV), media_type="audio/wav", filename="french_demo.wav")


@app.get("/api/wasapi/devices")
async def api_wasapi_devices():
    if not (WASAPI_AVAILABLE and wasapi_mod):
        return {"ok": False, "available": False, "error": WASAPI_ERROR, "devices": []}
    return {"ok": True, "available": True, "devices": wasapi_mod.list_loopback_devices()}


# --------------------------------------------------------------------------- #
# translation endpoints
# --------------------------------------------------------------------------- #


@app.get("/api/secrets")
async def api_get_secrets(_: None = Depends(require_sensitive_auth)):
    return {"ok": True, **gemini.key_status()}


@app.post("/api/secrets")
async def api_set_secrets(payload: Dict[str, Any], _: None = Depends(require_sensitive_auth)):
    key = payload.get("gemini_api_key")
    if key is not None and not isinstance(key, str):
        return JSONResponse({"ok": False, "error": "gemini_api_key 必须是字符串"}, status_code=400)
    gemini.save_secrets({"gemini_api_key": key})
    return {"ok": True, **gemini.key_status()}


@app.post("/api/translate")
async def api_translate(payload: Dict[str, Any], _: None = Depends(require_sensitive_auth)):
    text = str(payload.get("text") or "").strip()
    if not text:
        return JSONResponse({"ok": False, "error": "text 不能为空"}, status_code=400)
    cfg = STATE["cfg"]
    history = payload.get("history")
    if not isinstance(history, list):
        history = []
    target = str(payload.get("target_lang") or cfg.target_lang)
    model = str(payload.get("model") or cfg.gemini_model)
    result = await asyncio.to_thread(
        gemini.translate, text, target, cfg.context_prompt, history, model, cfg.proxy_url
    )
    return {"ok": bool(result.get("ok")), **result, "id": payload.get("id")}


@app.post("/api/translate/test")
async def api_translate_test(payload: Dict[str, Any] | None = None, _: None = Depends(require_sensitive_auth)):
    payload = payload or {}
    cfg = STATE["cfg"]
    model = str(payload.get("model") or cfg.gemini_model)
    proxy = str(payload.get("proxy_url") if payload.get("proxy_url") is not None else cfg.proxy_url)
    result = await asyncio.to_thread(gemini.test_connection, model, proxy)
    return {"ok": bool(result.get("ok")), **result}


@app.websocket("/ws/transcribe")
async def ws_transcribe(ws: WebSocket):
    await ws.accept()
    session = Session(ws)
    session._tasks.append(asyncio.create_task(session.preview_loop()))
    session._tasks.append(asyncio.create_task(session.heartbeat()))
    await session.send_json(
        {
            "type": "ready",
            "model_loaded": ENGINE.ready,
            "model_state": ENGINE.model_state,
            "num_threads": ENGINE.num_threads,
            "model_id": ENGINE.model_id or session.cfg.model_id,
            "language": language_payload(),
            "models": models_payload(),
            "translate": translate_payload(),
            "prompt": prompt_payload(),
            "config": asdict(session.cfg),
            "wasapi": {"available": WASAPI_AVAILABLE, "error": WASAPI_ERROR},
        }
    )
    try:
        while True:
            msg = await ws.receive()
            if msg["type"] == "websocket.disconnect":
                break
            if (data := msg.get("bytes")) is not None:
                await session.feed(data)
                continue
            text = msg.get("text")
            if not text:
                continue
            try:
                cmd = json.loads(text)
            except json.JSONDecodeError:
                continue
            kind = cmd.get("type")
            if kind == "config":
                payload = await apply_config({k: v for k, v in cmd.items() if k != "type"})
                await session.send_json(
                    {
                        "type": "config",
                        "config": asdict(STATE["cfg"]),
                        "num_threads": ENGINE.num_threads,
                        "model_loaded": ENGINE.ready,
                        "model_id": ENGINE.model_id or STATE["cfg"].model_id,
                        "language": language_payload(),
                        "models": models_payload(),
                        "translate": translate_payload(),
                        "prompt": prompt_payload(),
                        "model_state": ENGINE.model_state,
                        "load_ms": round(ENGINE.load_ms, 1),
                        "ok": payload.get("ok", True),
                    }
                )
            elif kind == "flush":
                await session.flush(manual=True)
                await session.send_json({"type": "flushed"})
            elif kind == "reset":
                session.rebuild_vad()
                session.buf.clear()
                session.sample_count = 0
                session.vad_offset = 0
                session.first_audio_ts = None
                await session.send_json({"type": "reset"})
            elif kind == "wasapi_start":
                await session.start_wasapi(int(cmd.get("device", -1)))
            elif kind == "wasapi_stop":
                await session.stop_wasapi()
            elif kind == "translate":
                text = str(cmd.get("text") or "").strip()
                fid = str(cmd.get("id") or f"manual{int(time.time() * 1000) % 100000}")
                if text:
                    asyncio.create_task(session.translate_item(fid, text, manual=True))
            elif kind == "prompt":
                payload = await apply_config({"context_prompt": str(cmd.get("text") or "")})
                await session.send_json(
                    {
                        "type": "prompt",
                        "prompt": prompt_payload(),
                        "model": payload,
                        "config": asdict(STATE["cfg"]),
                    }
                )
            elif kind == "ping":
                await session.send_json({"type": "pong", "t": cmd.get("t")})
    except WebSocketDisconnect:
        pass
    except Exception as exc:  # noqa: BLE001
        try:
            await session.send_json({"type": "error", "message": str(exc)})
        except Exception:  # noqa: BLE001
            pass
    finally:
        await session.close()

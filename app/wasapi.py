"""WASAPI loopback capture (Windows) via pyaudiowpatch — optional dependency."""
from __future__ import annotations

import threading
import time
from typing import Any, Dict, List

import numpy as np


def available() -> tuple[bool, str | None]:
    try:
        import pyaudiowpatch  # noqa: F401
    except Exception as exc:  # noqa: BLE001
        return False, f"{type(exc).__name__}: {exc}"
    return True, None


def list_loopback_devices() -> List[Dict[str, Any]]:
    import pyaudiowpatch as pyaudio

    p = pyaudio.PyAudio()
    out: List[Dict[str, Any]] = []
    default_index = -1
    try:
        try:
            default_index = int(p.get_default_wasapi_loopback()["index"])
        except Exception:  # noqa: BLE001
            default_index = -1
        wasapi_index = p.get_host_api_info_by_type(pyaudio.paWASAPI)["index"]
        for i in range(p.get_device_count()):
            try:
                d = p.get_device_info_by_index(i)
            except Exception:  # noqa: BLE001
                continue
            if d.get("hostApi") != wasapi_index:
                continue
            if not d.get("isLoopbackDevice"):
                continue
            out.append(
                {
                    "index": i,
                    "name": d.get("name", f"device-{i}"),
                    "channels": int(d.get("maxInputChannels", 2)),
                    "sample_rate": int(d.get("defaultSampleRate", 48000)),
                    "default": i == default_index,
                }
            )
    finally:
        p.terminate()
    # default render endpoint first: WASAPI loopback yields no packets on idle endpoints
    out.sort(key=lambda d: (not d["default"], d["index"]))
    return out


class LoopbackCapture(threading.Thread):
    """Capture default/selected loopback endpoint, emit 16 kHz mono int16 PCM."""

    def __init__(self, device_index: int, on_pcm, block_sec: float = 0.1) -> None:
        super().__init__(daemon=True, name=f"wasapi-loopback-{device_index}")
        self.device_index = device_index
        self.on_pcm = on_pcm
        self.block_sec = block_sec
        self._stop_evt = threading.Event()
        self.error: str | None = None
        self.sample_rate_in = 0
        self.channels = 0

    def stop(self) -> None:
        self._stop_evt.set()

    @staticmethod
    def _to_16k(x: np.ndarray, sr: int) -> np.ndarray:
        if sr == 16000 or x.size == 0:
            return x.astype(np.float32, copy=False)
        n_out = int(round(x.size * 16000 / sr))
        if n_out <= 0:
            return np.zeros(0, dtype=np.float32)
        idx = np.linspace(0, x.size - 1, n_out, dtype=np.float64)
        return np.interp(idx, np.arange(x.size, dtype=np.float64), x.astype(np.float64)).astype(np.float32)

    def run(self) -> None:  # noqa: C901
        import pyaudiowpatch as pyaudio

        p = pyaudio.PyAudio()
        stream = None
        try:
            info = p.get_device_info_by_index(self.device_index)
            rate = int(info.get("defaultSampleRate", 48000))
            ch = max(1, int(info.get("maxInputChannels", 2)))
            self.sample_rate_in, self.channels = rate, ch
            frames = max(256, int(rate * self.block_sec))
            stream = p.open(
                format=pyaudio.paFloat32,
                channels=ch,
                rate=rate,
                input=True,
                input_device_index=self.device_index,
                frames_per_buffer=frames,
            )
            while not self._stop_evt.is_set():
                raw = stream.read(frames, exception_on_overflow=False)
                x = np.frombuffer(raw, dtype=np.float32)
                if ch > 1:
                    x = x.reshape(-1, ch).mean(axis=1)
                x = self._to_16k(x, rate)
                pcm = np.clip(x * 32767.0, -32768, 32767).astype(np.int16).tobytes()
                self.on_pcm(pcm)
        except Exception as exc:  # noqa: BLE001
            self.error = f"{type(exc).__name__}: {exc}"
        finally:
            try:
                if stream is not None:
                    stream.stop_stream()
                    stream.close()
            except Exception:  # noqa: BLE001
                pass
            p.terminate()
            time.sleep(0)

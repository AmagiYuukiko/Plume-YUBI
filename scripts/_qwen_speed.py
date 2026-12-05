"""Quick throughput probe for the Qwen3-ASR 1.7B repo (HF mirror vs direct vs hf_transfer-ish)."""
from __future__ import annotations

import socket
import threading
import time
import urllib.request

REPO = "thieunv-asilla/sherpa-onnx-qwen3-asr-1.7B-int8"
FILE = "decoder.int8.onnx"
CANDIDATES = [
    ("hf-mirror", f"https://hf-mirror.com/{REPO}/resolve/main/{FILE}"),
    ("hf-direct", f"https://huggingface.co/{REPO}/resolve/main/{FILE}"),
    ("modelscope-mirror", f"https://hf-mirror.com/{REPO}/resolve/main/{FILE}?download=true"),
]
SECONDS = 4.0


def fetch(url: str, start: int, size: int, sink: list, idx: int) -> None:
    req = urllib.request.Request(url, headers={"Range": f"bytes={start}-{start + size - 1}", "User-Agent": "curl/8"})
    t0 = time.perf_counter()
    got = 0
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            while time.perf_counter() - t0 < SECONDS:
                chunk = r.read(65536)
                if not chunk:
                    break
                got += len(chunk)
    except Exception:  # noqa: BLE001
        pass
    sink[idx] = got / max(time.perf_counter() - t0, 1e-6)


def probe(name: str, url: str, conns: int) -> float:
    sink = [0.0] * conns
    chunk = 32 * 1024 * 1024
    threads = [threading.Thread(target=fetch, args=(url, i * chunk, chunk, sink, i)) for i in range(conns)]
    t0 = time.perf_counter()
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    total = sum(sink)
    dt = time.perf_counter() - t0
    print(f"  {name:18s} conns={conns:2d}  {total / 1e6:.2f} MB/s aggregate  ({total * dt / 1e6:.1f} MB moved)")
    return total


def main() -> None:
    socket.setdefaulttimeout(15)
    for name, url in CANDIDATES:
        try:
            probe(name, url, 1)
            probe(name, url, 12)
        except Exception as exc:  # noqa: BLE001
            print(f"  {name}: ERR {type(exc).__name__} {exc}")


if __name__ == "__main__":
    main()

"""Sustained (30 s) throughput probe over several hosts / connection counts.

    .\\.venv\\Scripts\\python.exe scripts\\_qwen_sustained.py
"""
from __future__ import annotations

import threading
import time
import urllib.request

REPO = "thieunv-asilla/sherpa-onnx-qwen3-asr-1.7B-int8"
FILE = "encoder.int8.onnx"
SECONDS = 30.0
HOSTS = {
    "hf-direct": f"https://huggingface.co/{REPO}/resolve/main/{FILE}",
    "hf-mirror": f"https://hf-mirror.com/{REPO}/resolve/main/{FILE}",
}


def worker(url: str, start: int, span: int, sink: list, idx: int) -> None:
    req = urllib.request.Request(
        url, headers={"Range": f"bytes={start}-{start + span - 1}", "User-Agent": "curl/8"}
    )
    got = 0
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            while time.perf_counter() - t0 < SECONDS:
                chunk = r.read(32768)
                if not chunk:
                    break
                got += len(chunk)
    except Exception:  # noqa: BLE001
        pass
    sink[idx] = got / max(time.perf_counter() - t0, 1e-6)


def probe(name: str, url: str, conns: int) -> float:
    sink = [0.0] * conns
    span = 8 * 1024 * 1024
    threads = [threading.Thread(target=worker, args=(url, i * span, span, sink, i)) for i in range(conns)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    total = sum(sink)
    print(f"  {name:10s} conns={conns:2d}  {total / 1e6:5.2f} MB/s   -> 2.4 GB in {2400 / max(total / 1e6, 0.01) / 60:5.1f} min", flush=True)
    return total


if __name__ == "__main__":
    for host, url in HOSTS.items():
        for c in (4, 12, 32):
            probe(host, url, c)

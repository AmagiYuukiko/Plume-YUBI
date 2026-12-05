"""Probe download sources: 5s throughput, 1 vs N connections, Range requests."""
from __future__ import annotations

import concurrent.futures as cf
import time
import urllib.request

UA = {"User-Agent": "Mozilla/5.0", "Accept": "*/*"}

MS = "https://www.modelscope.cn/api/v1/models/csukuangfj/sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01/repo?Revision=master&FilePath="
HF = "https://hf-mirror.com/csukuangfj/sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01/resolve/main/"
GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01.tar.bz2"

TARGETS = {
    "MS.data(1)": (MS + "encoder.int8.onnx.data", 1),
    "MS.data(8)": (MS + "encoder.int8.onnx.data", 8),
    "HF.data(1)": (HF + "encoder.int8.onnx.data", 1),
    "HF.data(8)": (HF + "encoder.int8.onnx.data", 8),
    "GH.tar(1)": (GH, 1),
    "GH.tar(8)": (GH, 8),
}
SEC = 5.0
CHUNK = 1 << 16


def fetch_range(url: str, start: int, end: int, deadline: float) -> int:
    req = urllib.request.Request(url, headers={**UA, "Range": f"bytes={start}-{end}"})
    got = 0
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            while time.time() < deadline:
                b = r.read(CHUNK)
                if not b:
                    break
                got += len(b)
    except Exception:  # noqa: BLE001
        pass
    return got


def probe(name: str, url: str, conns: int) -> None:
    # head-ish to learn size; cohere data is 2.73 GB, tarball unknown so big windows
    span = 400 * 1024 * 1024
    deadline = time.time() + SEC
    per = span // conns
    with cf.ThreadPoolExecutor(max_workers=conns) as ex:
        futs = [ex.submit(fetch_range, url, i * per, (i + 1) * per - 1, deadline) for i in range(conns)]
        total = sum(f.result() for f in futs)
    print(f"{name:12s} {total/1024/1024:7.2f} MB / {SEC:.0f}s = {total/1024/SEC:7.1f} KB/s", flush=True)


if __name__ == "__main__":
    for name, (url, c) in TARGETS.items():
        probe(name, url, c)

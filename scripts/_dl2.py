"""Resumable multi-connection downloader (chunked, per-chunk .part files).

Usage:  python scripts/_dl2.py URL OUT_PATH [--conns N] [--chunk-mb M]
Chunks live next to OUT_PATH as ``OUT_PATH.cN.part``; re-running resumes each chunk
from its current byte count. When every chunk are complete they are concatenated.

NOTE 续传时 **不要改 --chunk-mb**：分块编号 i 是按 chunk 大小算出来的，
换大小会让 `c0..cN` 指向完全不同的字节区间，旧 part 被当成「已下一部分」复用，
拼出来的文件就是错的（本项目踩过一次，2.3 GB 白下）。要么保持同一 chunk 大小，
要么先删掉所有 ``.cN.part`` 再换。下完务必用 HF API 的 ``lfs.sha256`` 校验。
"""
from __future__ import annotations

import argparse
import concurrent.futures as cf
import os
import sys
import time
import urllib.request

UA = {"User-Agent": "Mozilla/5.0"}
LOCK = None


def head_size(url: str) -> int:
    req = urllib.request.Request(url, headers=UA, method="HEAD")
    with urllib.request.urlopen(req, timeout=30) as r:
        return int(r.headers["Content-Length"])


def fetch_chunk(url: str, start: int, end: int, path: str, stop_evt) -> None:
    have = os.path.getsize(path) if os.path.exists(path) else 0
    if have > end - start + 1:
        have = 0
        open(path, "wb").close()
    want = end - start + 1
    if have >= want:
        return
    req = urllib.request.Request(url, headers={**UA, "Range": f"bytes={start + have}-{end}"})
    with urllib.request.urlopen(req, timeout=60) as r, open(path, "ab") as f:
        while not stop_evt.is_set():
            b = r.read(1 << 16)
            if not b:
                break
            f.write(b)
            have += len(b)
            if have >= want:
                break


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("url")
    ap.add_argument("out")
    ap.add_argument("--conns", type=int, default=16)
    ap.add_argument("--chunk-mb", type=int, default=32)
    a = ap.parse_args()

    total = head_size(a.url)
    print(f"[dl] {a.out}: {total/1024/1024:.1f} MB via {a.conns} conns", flush=True)
    if os.path.exists(a.out) and os.path.getsize(a.out) == total:
        print("[dl] already complete", flush=True)
        return 0

    chunk = a.chunk_mb * 1024 * 1024
    parts = []
    for i, start in enumerate(range(0, total, chunk)):
        end = min(total - 1, start + chunk - 1)
        parts.append((i, start, end, f"{a.out}.c{i}.part"))

    stop_evt = __import__("threading").Event()
    t0 = time.time()
    done_bytes = 0
    with cf.ThreadPoolExecutor(max_workers=a.conns) as ex:
        futs = {ex.submit(fetch_chunk, a.url, s, e, p, stop_evt): (i, s, e, p) for i, s, e, p in parts}
        pending = set(futs)
        last = 0.0
        while pending:
            time.sleep(2.0)
            got = sum(os.path.getsize(p) for *_, p in parts if os.path.exists(p))
            if time.time() - last > 10:
                last = time.time()
                el = max(1e-6, time.time() - t0)
                print(
                    f"[dl] {got/1024/1024:7.1f}/{total/1024/1024:.1f} MB "
                    f"{got/1024/1024/el:5.2f} MB/s  eta {(total-got)/1024/1024/max(got/1024/1024/el,0.01)/60:4.1f} min",
                    flush=True,
                )
            pending = {f for f in pending if not f.done()}
            for f in list(futs):
                if f.done() and f in pending:
                    pass
        for f in futs:
            try:
                f.result()
            except Exception as exc:  # noqa: BLE001
                print(f"[dl] chunk error: {type(exc).__name__}: {exc}", flush=True)

    got = sum(os.path.getsize(p) for *_, p in parts if os.path.exists(p))
    print(f"[dl] downloaded {got/1024/1024:.1f} MB in {(time.time()-t0):.0f}s", flush=True)
    if got != total:
        print(f"[dl] INCOMPLETE ({got} != {total}) — rerun to resume", flush=True)
        return 1

    with open(a.out, "wb") as out:
        for *_, p in parts:
            with open(p, "rb") as f:
                while True:
                    b = f.read(1 << 22)
                    if not b:
                        break
                    out.write(b)
    for *_, p in parts:
        os.remove(p)
    print(f"[dl] OK {a.out} {os.path.getsize(a.out)} bytes", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())

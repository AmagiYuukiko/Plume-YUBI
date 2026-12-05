"""Parallel range downloader for hf-mirror (multi-connection, resumable)."""
import os, sys, time, threading, urllib.request, urllib.error, json

BASE = "https://hf-mirror.com/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/main"
FILES = ["encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"]
OUTDIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "models",
                      "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
NTHREADS = 16
UA = {"User-Agent": "Mozilla/5.0 parakeet-workbench-dl"}


def url(name):
    return f"{BASE}/{name}?download=true"


def probe(name):
    req = urllib.request.Request(url(name), headers={**UA, "Range": "bytes=0-0"})
    with urllib.request.urlopen(req, timeout=30) as r:
        cr = r.headers.get("Content-Range", "")
        total = r.headers.get("X-Linked-Size")
        if total:
            return int(total)
        return int(cr.split("/")[-1])


lock = threading.Lock()
done = 0


def worker(name, dst, start, end, retries=6):
    global done
    p = start
    while p <= end:
        hi = min(p + 512 * 1024, end)
        ok = False
        for attempt in range(retries):
            try:
                req = urllib.request.Request(url(name), headers={**UA, "Range": f"bytes={p}-{hi}"})
                with urllib.request.urlopen(req, timeout=60) as r:
                    buf = r.read()
                if len(buf) != hi - p + 1:
                    raise IOError(f"short read {len(buf)} != {hi-p+1}")
                with lock:
                    with open(dst, "r+b") as f:
                        f.seek(p)
                        f.write(buf)
                    done += len(buf)
                p = hi + 1
                ok = True
                break
            except Exception as e:  # noqa
                time.sleep(1.5 * (attempt + 1))
        if not ok:
            raise RuntimeError(f"failed range {p}-{hi} of {name}")


def download(name):
    dst = os.path.join(OUTDIR, name)
    total = probe(name)
    if os.path.exists(dst) and os.path.getsize(dst) == total:
        print(f"[skip] {name} already complete ({total} bytes)", flush=True)
        return
    os.makedirs(OUTDIR, exist_ok=True)
    with open(dst, "wb") as f:
        f.truncate(total)
    global done
    done = 0
    n = min(NTHREADS, max(1, total // (256 * 1024)))
    chunk = total // n
    ths = []
    t0 = time.time()
    for i in range(n):
        s = i * chunk
        e = total - 1 if i == n - 1 else (i + 1) * chunk - 1
        t = threading.Thread(target=worker, args=(name, dst, s, e), daemon=True)
        t.start()
        ths.append(t)
    last = 0
    while any(t.is_alive() for t in ths):
        time.sleep(2)
        if done - last > 8 * 1024 * 1024 or time.time() - t0 < 3:
            last = done
            el = time.time() - t0
            print(f"  {name}: {done/1e6:.1f}/{total/1e6:.1f} MB  {done/1e6/el:.2f} MB/s  "
                  f"eta {(total-done)/max(done/el,1)/60:.1f} min", flush=True)
    for t in ths:
        t.join()
    assert os.path.getsize(dst) == total, "size mismatch"
    print(f"[ok] {name} {total} bytes in {time.time()-t0:.0f}s", flush=True)


if __name__ == "__main__":
    for f in FILES:
        download(f)
    print("ALL DONE", flush=True)

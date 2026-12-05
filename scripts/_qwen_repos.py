import json
import urllib.request

REPOS = [
    "csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
    "solavr/sherpa-onnx-qwen3-asr-1.7B-int8",
    "thieunv-asilla/sherpa-onnx-qwen3-asr-1.7B-int8",
    "ilmina/qwen3-asr-1.7b-sherpa-onnx",
]


def get(url: str, t: int = 40) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "curl/8"})
    return urllib.request.urlopen(req, timeout=t).read().decode("utf-8", "replace")


for repo in REPOS:
    try:
        d = json.loads(get("https://hf-mirror.com/api/models/" + repo + "?blobs=true"))
        print("==", repo)
        total = 0
        for f in d.get("siblings", []):
            size = f.get("size") or 0
            total += size
            print("    %9.1f MB  %s" % (size / 1e6, f["rfilename"]))
        print("    total %.2f GB" % (total / 1e9))
    except Exception as exc:  # noqa: BLE001
        print("==", repo, "ERR", type(exc).__name__, exc)

import urllib.request

CANDS = [
    ("modelscope thieunv 1.7B", "https://www.modelscope.cn/api/v1/models/thieunv-asilla/sherpa-onnx-qwen3-asr-1.7B-int8/repo?Revision=master&FilePath=encoder.int8.onnx"),
    ("modelscope solavr 1.7B", "https://www.modelscope.cn/api/v1/models/solavr/sherpa-onnx-qwen3-asr-1.7B-int8/repo?Revision=master&FilePath=encoder.int8.onnx"),
    ("modelscope csukuangfj2 0.6B", "https://www.modelscope.cn/api/v1/models/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/repo?Revision=master&FilePath=encoder.int8.onnx"),
]
for name, url in CANDS:
    req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "curl/8"})
    try:
        r = urllib.request.urlopen(req, timeout=20)
        print(name, r.status, "len=", r.headers.get("Content-Length"), "ranges=", r.headers.get("Accept-Ranges"))
    except Exception as exc:  # noqa: BLE001
        print(name, "ERR", getattr(exc, "code", type(exc).__name__))

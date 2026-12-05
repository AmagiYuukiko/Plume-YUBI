"""Local stand-in for the Gemini ``generateContent`` endpoint.

Why: the real endpoint needs a key, and mainland networks need a proxy. This
mock lets the end-to-end test exercise the whole chain — WS ``final`` ->
async translate -> ``translation`` event, context stitching, correction field,
and the 429 retry path — without any cloud access.

Usage (in-process)::

    from mock_gemini import MockGemini
    srv = MockGemini(port=0).start()
    os.environ["GEMINI_API_BASE"] = srv.base_url
    ...
    srv.requests()   # inspected payloads
    srv.stop()

Behaviour
---------
* request body contains ``"ping"``                     -> plain short answer
* otherwise (translation)                              -> JSON
  ``{"corrected_source": ..., "translation": ...}``
* ``fail_first=n``  -> the first *n* translation calls answer HTTP 429
  (exercises the client's retry branch)
"""
from __future__ import annotations

import json
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Tuple

#: deterministic "correction": the local ASR drops the syllable of «entièrement»
FIXES: List[Tuple[str, str]] = [
    ("tirement", "entièrement"),
    ("Sherpa ONNX", "Sherpa-ONNX"),
    ("Qualcomm Snap Dragon", "Qualcomm Snapdragon"),
]


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args: Any) -> None:  # silence stderr spam
        return

    # -- helpers -----------------------------------------------------------
    def _body(self) -> str:
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length).decode("utf-8", "replace") if length else ""

    def _json(self, code: int, payload: Dict[str, Any]) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        server: "MockGemini" = self.server.owner  # type: ignore[attr-defined]
        if self.path.startswith("/_log"):
            return self._json(200, {"requests": server.requests(), "fail_first": server.fail_first})
        if self.path.startswith("/_reset"):
            with server.lock:
                server._log.clear()
                server.fail_first = server.reinit_fail
            return self._json(200, {"ok": True})
        return self._json(404, {"error": "not found"})

    def do_POST(self) -> None:  # noqa: N802
        server: "MockGemini" = self.server.owner  # type: ignore[attr-defined]
        raw = self._body()
        try:
            body = json.loads(raw)
        except json.JSONDecodeError:
            body = {}
        prompt = ""
        for part in (body.get("contents") or [{}])[0].get("parts") or []:
            prompt += part.get("text") or ""
        system = ""
        for part in ((body.get("systemInstruction") or {}).get("parts") or []):
            system += part.get("text") or ""
        server.record(
            {
                "path": self.path,
                "api_key": self.headers.get("x-goog-api-key"),
                "prompt": prompt,
                "system": system,
                "generationConfig": body.get("generationConfig") or {},
            }
        )

        if "ping" in prompt and len(prompt) < 40:
            return self._json(
                200,
                {"candidates": [{"content": {"parts": [{"text": "pong"}]}}], "usageMetadata": {}},
            )

        with server.lock:
            if server.fail_first > 0:
                server.fail_first -= 1
                return self._json(
                    429,
                    {"error": {"code": 429, "status": "RESOURCE_EXHAUSTED", "message": "mock quota exhausted"}},
                )

        # extract the utterance ("【待处理的识别结果】" block) and "correct" it
        source = prompt.split("【待处理的识别结果】")[-1].strip() or prompt.strip()
        corrected = source
        for bad, good in FIXES:
            corrected = corrected.replace(bad, good)
        target = "zh"
        if "语言代码" in system:
            try:
                target = system.split("语言代码")[1].split("）")[0].strip() or target
            except IndexError:
                pass
        prefix = {"zh": "【中】", "en": "【EN】", "fr": "【FR】", "ja": "【JA】", "ko": "【KO】"}.get(target, "【TR】")
        payload = {"corrected_source": corrected, "translation": f"{prefix}{corrected}"}
        return self._json(
            200,
            {
                "candidates": [
                    {"content": {"parts": [{"text": json.dumps(payload, ensure_ascii=False)}]}}
                ],
                "usageMetadata": {"promptTokenCount": len(prompt) // 4, "candidatesTokenCount": 16},
            },
        )


class MockGemini:
    def __init__(self, port: int = 0, fail_first: int = 0) -> None:
        self.httpd = ThreadingHTTPServer(("127.0.0.1", port), _Handler)
        self.httpd.owner = self  # type: ignore[attr-defined]
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self.base_url = f"http://127.0.0.1:{self.port}/v1beta"
        self.fail_first = fail_first
        self.reinit_fail = fail_first
        self.lock = threading.Lock()
        self._log: List[Dict[str, Any]] = []
        self._thread: threading.Thread | None = None

    def record(self, item: Dict[str, Any]) -> None:
        with self.lock:
            self._log.append(item)

    def requests(self) -> List[Dict[str, Any]]:
        with self.lock:
            return list(self._log)

    def translations(self) -> List[Dict[str, Any]]:
        return [r for r in self.requests() if "【待处理的识别结果】" in r["prompt"]]

    def start(self) -> "MockGemini":
        self._thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        try:
            self.httpd.shutdown()
        except Exception:  # noqa: BLE001
            pass
        try:
            self.httpd.server_close()
        except Exception:  # noqa: BLE001
            pass


if __name__ == "__main__":  # manual smoke: python scripts/mock_gemini.py 8899 [fail_first]
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8899
    fail = int(sys.argv[2]) if len(sys.argv) > 2 else 0
    srv = MockGemini(port=port, fail_first=fail).start()
    print(f"mock Gemini on {srv.base_url} (fail_first={fail})", flush=True)
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        srv.stop()

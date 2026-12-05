"""Gemini translation client for the workbench — plain REST, no vendor SDK.

Design notes
------------
* The API key lives in ``config/secrets.json`` (git-ignored) or ``GEMINI_API_KEY``;
  it is never written to logs and only ever leaves this module masked.
* Mainland networks need a proxy. Resolution order: the explicit setting
  (``proxy_url``) -> ``HTTPS_PROXY`` / ``ALL_PROXY`` style environment variables ->
  the Windows system proxy that ``urllib.request.getproxies()`` reads from the
  registry (WinINET). ``resolve_proxy()`` reports which one won so the UI can show it.
* The model is asked for strict JSON ``{"corrected_source", "translation"}``:
  it first repairs ASR homophones / terminology using the user prompt and the
  previous turns, then translates. We never overwrite the local transcript.
"""
from __future__ import annotations

import json
import os
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

ROOT = Path(__file__).resolve().parents[1]
CONFIG_DIR = ROOT / "config"
SECRETS_PATH = CONFIG_DIR / "secrets.json"
API_ROOT = "https://generativelanguage.googleapis.com/v1beta"


def api_root() -> str:
    """Base URL for the REST calls.

    ``GEMINI_API_BASE`` is honoured so the test-suite can point the whole chain at
    a local mock server (the real endpoint is unreachable without a key anyway).
    """
    return (os.environ.get("GEMINI_API_BASE") or API_ROOT).rstrip("/")

DEFAULT_MODEL = "gemini-2.5-flash"
MODEL_CHOICES = ["gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash", "gemini-2.5-flash-lite"]
TARGET_CHOICES = {
    "zh": "简体中文",
    "en": "English",
    "fr": "Français",
    "ja": "日本語",
    "ko": "한국어",
    "de": "Deutsch",
    "es": "Español",
}

RESPONSE_SCHEMA: Dict[str, Any] = {
    "type": "object",
    "properties": {
        "corrected_source": {"type": "string"},
        "translation": {"type": "string"},
    },
    "required": ["corrected_source", "translation"],
}

SYSTEM_TEMPLATE = """你在为一个「法语实时转写工作台」做后处理。用户给出的是本地 ASR（语音识别）的原始法语转写，
可能有同音字、专有名词、术语、缩写错误。

你的任务分两步：
1. 依据【对话背景/术语表】和【前文对照】修正识别错误，尤其是人名、公司名、产品名、术语、缩写。
   只做必要的修正，不要改写句式，不要增删信息；如果原文已经正确，corrected_source 必须与原文完全一致。
2. 把修正后的原文翻译成{target_name}（语言代码 {target}）。译文要自然、准确、保持术语一致，
   不要解释、不要加引号、不要输出任何额外文字。

只输出 JSON：{{"corrected_source": "...", "translation": "..."}}"""


# --------------------------------------------------------------------------
# secrets
# --------------------------------------------------------------------------
def load_secrets() -> Dict[str, Any]:
    try:
        with SECRETS_PATH.open("r", encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, dict) else {}
    except (OSError, json.JSONDecodeError):
        return {}


def save_secrets(patch: Dict[str, Any]) -> Dict[str, Any]:
    data = load_secrets()
    for k, v in patch.items():
        if v is None:
            data.pop(k, None)
        elif isinstance(v, str) and not v.strip():
            data.pop(k, None)
        else:
            data[k] = v
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    tmp = SECRETS_PATH.with_suffix(".tmp")
    with tmp.open("w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    tmp.replace(SECRETS_PATH)
    return data


def mask_key(key: str) -> str:
    if not key:
        return ""
    if len(key) <= 8:
        return "***"
    return f"{key[:4]}…{key[-4:]}"


def resolve_key() -> Tuple[str, str]:
    """Return (key, source) where source is 'config/secrets.json' | 'GEMINI_API_KEY' | ''."""
    key = str(load_secrets().get("gemini_api_key") or "").strip()
    if key:
        return key, "config/secrets.json"
    env = (os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY") or "").strip()
    if env:
        return env, "环境变量 GEMINI_API_KEY"
    return "", ""


def key_status() -> Dict[str, Any]:
    key, source = resolve_key()
    return {"has_key": bool(key), "masked": mask_key(key), "source": source}


# --------------------------------------------------------------------------
# proxy
# --------------------------------------------------------------------------
def _env_proxy() -> Tuple[str, str]:
    for name in ("GEMINI_PROXY", "HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy", "HTTP_PROXY", "http_proxy"):
        val = (os.environ.get(name) or "").strip()
        if val:
            return val, f"环境变量 {name}"
    return "", ""


def _system_proxy() -> Tuple[str, str]:
    try:
        proxies = urllib.request.getproxies()
    except Exception:  # noqa: BLE001
        return "", ""
    for scheme in ("https", "http"):
        val = (proxies.get(scheme) or "").strip()
        if val:
            return val, f"Windows 系统代理（{scheme}）"
    return "", ""


def resolve_proxy(override: str = "") -> Tuple[str, str]:
    override = (override or "").strip()
    if override:
        return override, "界面设置 proxy_url"
    val, src = _env_proxy()
    if val:
        return val, src
    val, src = _system_proxy()
    if val:
        return val, src
    return "", "直连"


def _opener(proxy: str) -> urllib.request.OpenerDirector:
    if proxy:
        handler = urllib.request.ProxyHandler({"http": proxy, "https": proxy})
    else:
        handler = urllib.request.ProxyHandler({})  # explicit: do not fall back to env
    return urllib.request.build_opener(handler)


# --------------------------------------------------------------------------
# REST call
# --------------------------------------------------------------------------
class GeminiError(RuntimeError):
    def __init__(self, message: str, status: int = 0, body: str = "") -> None:
        super().__init__(message)
        self.status = status
        self.body = body


def _post(url: str, payload: Dict[str, Any], key: str, proxy: str, timeout: float) -> Dict[str, Any]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if key:
        headers["x-goog-api-key"] = key
    req = urllib.request.Request(url, data=data, headers=headers, method="POST")
    opener = _opener(proxy)
    try:
        with opener.open(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8", "replace"))
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", "replace")[:800]
        raise GeminiError(f"HTTP {exc.code}: {_short_err(body)}", exc.code, body) from None
    except urllib.error.URLError as exc:
        raise GeminiError(f"网络错误：{exc.reason}") from None
    except TimeoutError:
        raise GeminiError("请求超时") from None


def _short_err(body: str) -> str:
    try:
        j = json.loads(body)
        msg = (j.get("error") or {}).get("message") or body
        return str(msg)[:300]
    except Exception:  # noqa: BLE001
        return body[:300]


def _build_user_prompt(text: str, context_prompt: str, history: List[Dict[str, str]]) -> str:
    parts = []
    if context_prompt.strip():
        parts.append("【对话背景/术语表】\n" + context_prompt.strip())
    if history:
        rows = []
        for item in history:
            src = (item.get("source") or "").strip()
            dst = (item.get("translation") or "").strip()
            if src:
                rows.append(f"- 原文：{src}\n  译文：{dst}")
        if rows:
            parts.append("【前文对照（供术语与上下文参考）】\n" + "\n".join(rows))
    parts.append("【待处理的识别结果】\n" + text.strip())
    return "\n\n".join(parts)


def translate(
    text: str,
    target_lang: str = "zh",
    context_prompt: str = "",
    history: Optional[List[Dict[str, str]]] = None,
    model: str = DEFAULT_MODEL,
    proxy_url: str = "",
    timeout: float = 15.0,
    retries: int = 1,
) -> Dict[str, Any]:
    """Correct + translate one utterance. Returns a dict, never raises."""
    text = (text or "").strip()
    t0 = time.perf_counter()
    if not text:
        return {"ok": False, "error": "空文本", "ms": 0}
    key, key_src = resolve_key()
    if not key:
        return {
            "ok": False,
            "error": "未配置 Gemini API Key（在「云端翻译」里填入或设置 GEMINI_API_KEY）",
            "ms": round((time.perf_counter() - t0) * 1000, 1),
        }
    proxy, proxy_src = resolve_proxy(proxy_url)
    model = (model or DEFAULT_MODEL).strip() or DEFAULT_MODEL
    target_name = TARGET_CHOICES.get(target_lang, target_lang)
    payload = {
        "systemInstruction": {
            "parts": [{"text": SYSTEM_TEMPLATE.format(target_name=target_name, target=target_lang)}]
        },
        "contents": [
            {
                "role": "user",
                "parts": [{"text": _build_user_prompt(text, context_prompt, history or [])}],
            }
        ],
        "generationConfig": {
            "temperature": 0.2,
            "responseMimeType": "application/json",
            "responseSchema": RESPONSE_SCHEMA,
        },
    }
    url = f"{api_root()}/models/{model}:generateContent"
    attempt = 0
    last: Optional[GeminiError] = None
    while attempt <= retries:
        attempt += 1
        try:
            body = _post(url, payload, key, proxy, timeout)
            raw = (
                (body.get("candidates") or [{}])[0]
                .get("content", {})
                .get("parts", [{}])[0]
                .get("text", "")
            )
            parsed = _parse_json(raw)
            if parsed is None:
                return {
                    "ok": False,
                    "error": "模型返回的不是 JSON",
                    "raw": raw[:400],
                    "ms": round((time.perf_counter() - t0) * 1000, 1),
                    "model": model,
                    "proxy": proxy_src,
                }
            usage = body.get("usageMetadata") or {}
            return {
                "ok": True,
                "corrected_source": str(parsed.get("corrected_source") or text).strip(),
                "translation": str(parsed.get("translation") or "").strip(),
                "ms": round((time.perf_counter() - t0) * 1000, 1),
                "model": model,
                "target": target_lang,
                "proxy": proxy_src,
                "key_source": key_src,
                "tokens": {
                    "prompt": usage.get("promptTokenCount"),
                    "output": usage.get("candidatesTokenCount"),
                },
            }
        except GeminiError as exc:
            last = exc
            retryable = exc.status in (429, 500, 502, 503, 504) or exc.status == 0
            if attempt <= retries and retryable:
                time.sleep(1.2)
                continue
            break
    err = last
    return {
        "ok": False,
        "error": str(err) if err else "未知错误",
        "status": getattr(err, "status", 0),
        "ms": round((time.perf_counter() - t0) * 1000, 1),
        "model": model,
        "proxy": proxy_src,
    }


def _parse_json(raw: str) -> Optional[Dict[str, Any]]:
    raw = (raw or "").strip()
    if not raw:
        return None
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        pass
    start, end = raw.find("{"), raw.rfind("}")
    if start >= 0 and end > start:
        try:
            return json.loads(raw[start : end + 1])
        except json.JSONDecodeError:
            return None
    return None


def test_connection(model: str = DEFAULT_MODEL, proxy_url: str = "", timeout: float = 15.0) -> Dict[str, Any]:
    """Probe key + proxy without translating anything meaningful."""
    key, key_src = resolve_key()
    proxy, proxy_src = resolve_proxy(proxy_url)
    model = (model or DEFAULT_MODEL).strip() or DEFAULT_MODEL
    payload = {
        "contents": [{"role": "user", "parts": [{"text": "ping"}]}],
        "generationConfig": {"maxOutputTokens": 8, "temperature": 0},
    }
    url = f"{api_root()}/models/{model}:generateContent"
    t0 = time.perf_counter()
    try:
        body = _post(url, payload, key, proxy, timeout)
        ms = round((time.perf_counter() - t0) * 1000, 1)
        text = ""
        try:
            text = body["candidates"][0]["content"]["parts"][0]["text"][:60]
        except Exception:  # noqa: BLE001
            pass
        ok = bool(text) or bool(key)
        return {
            "ok": ok,
            "reachable": True,
            "status": 200,
            "ms": ms,
            "model": model,
            "proxy": proxy_src,
            "proxy_url": proxy,
            "key_source": key_src or "未配置",
            "sample": text,
            "message": "连通且鉴权通过" if ok else "网络可达，但未配置 Key",
        }
    except GeminiError as exc:
        ms = round((time.perf_counter() - t0) * 1000, 1)
        reachable = exc.status in (400, 401, 403, 429)
        return {
            "ok": False,
            "reachable": reachable,
            "status": exc.status,
            "ms": ms,
            "model": model,
            "proxy": proxy_src,
            "proxy_url": proxy,
            "key_source": key_src or "未配置",
            "error": str(exc),
            "message": (
                "网络可达（Gemini 返回鉴权类错误，说明代理通路正常，填入有效 Key 即可）"
                if reachable and not key
                else str(exc)
            ),
        }

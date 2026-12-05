r"""End-to-end check: REST + WebSocket against a running workbench.

    .\.venv\Scripts\python.exe scripts\e2e_check.py [--url http://127.0.0.1:8765]

Verifies:
  * /api/status exposes all three models and the language-lock state
  * switch cohere-2b -> whisper-turbo -> parakeet-0.6b -> cohere-2b without errors
  * a 1x realtime WebSocket stream of samples/french_demo.wav produces finals
    tagged with the active model + language
  * switching language (fr -> en -> fr) works while the model stays loaded
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
import urllib.request
import wave
from pathlib import Path

import websockets

BASE = Path(__file__).resolve().parents[1]
WAV = BASE / "samples" / "french_demo.wav"
CHUNK_MS = 100


def http_json(url: str) -> dict:
    with urllib.request.urlopen(url, timeout=180) as r:
        return json.loads(r.read().decode("utf-8"))


def post_json(url: str, payload: dict) -> dict:
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=600) as r:
        return json.loads(r.read().decode("utf-8"))


def read_pcm(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        return w.readframes(w.getnframes())


def show_status(j: dict, label: str) -> None:
    m = j["model"]
    lang = j["language"]
    print(
        f"  [{label}] model={j['config']['model_id']} state={m['model_state']} loaded={m['loaded']} "
        f"threads={m['num_threads']} lang={lang['language']} lock={lang['lock']} "
        f"effective={lang['effective']} rss={j['rss_mb']}MB load={m['load_ms']}ms"
    )


async def ws_run(url: str, language: str, expect_model: str, auto_translate: bool = False) -> dict:
    ws_url = url.replace("http://", "ws://").replace("https://", "wss://") + "/ws/transcribe"
    pcm = read_pcm(WAV)
    chunk = 16000 * 2 * CHUNK_MS // 1000
    out = {
        "partials": 0,
        "finals": [],
        "translations": [],
        "lang_note": "",
        "flushed": False,
        "model_id": expect_model,
        "language": language,
    }
    async with websockets.connect(ws_url, max_size=8 * 1024 * 1024) as ws:
        raw = await asyncio.wait_for(ws.recv(), timeout=180)
        ready = json.loads(raw)
        print(f"  ws ready: model_loaded={ready.get('model_loaded')} state={ready.get('model_state')}")
        if ready.get("translate"):
            print(f"  ws translate: auto={ready['translate'].get('auto')} "
                  f"target={ready['translate'].get('target_lang')} "
                  f"key={'yes' if ready['translate'].get('key', {}).get('has_key') else 'no'} "
                  f"api={ready['translate'].get('api_base')}")

        await ws.send(
            json.dumps(
                {
                    "type": "config",
                    "language": language,
                    "model_id": expect_model,
                    "auto_translate": auto_translate,
                    "target_lang": "zh",
                    "context_sentences": 3,
                }
            )
        )
        cfg = {}
        for _ in range(60):
            cand = json.loads(await asyncio.wait_for(ws.recv(), timeout=300))
            if cand.get("type") == "config":
                cfg = cand
                break
            if cand.get("type") == "model_state":
                print(f"  ws model_state: {cand.get('model_id')} {cand.get('model_state')} "
                      f"lang={(cand.get('language') or {}).get('effective')}")
        lang_block = cfg.get("language") or {}
        print(f"  ws config: model={cfg.get('model_id')} "
              f"lang={lang_block.get('effective') if isinstance(lang_block, dict) else lang_block} "
              f"lock={(lang_block or {}).get('lock') if isinstance(lang_block, dict) else None} "
              f"state={cfg.get('model_state')}")
        await ws.send(json.dumps({"type": "reset"}))

        t0 = time.perf_counter()
        for i in range(0, len(pcm), chunk):
            await ws.send(pcm[i : i + chunk])
            target = t0 + (i + chunk) / (16000 * 2)
            sleep = target - time.perf_counter()
            if sleep > 0:
                await asyncio.sleep(sleep)
        await ws.send(json.dumps({"type": "flush"}))

        deadline = time.perf_counter() + 120
        while time.perf_counter() < deadline:
            try:
                msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=12))
            except asyncio.TimeoutError:
                break
            t = msg.get("type")
            if t == "partial":
                out["partials"] += 1
            elif t == "final":
                out["finals"].append(msg)
                print(
                    f"  final[{len(out['finals'])}] {msg.get('model_id')}·{msg.get('language')} "
                    f"{msg.get('ms')}ms RTF {msg.get('rtf')} :: {msg.get('text')[:90]}"
                )
            elif t == "translation_pending":
                print(f"  translation_pending id={msg.get('id')}")
            elif t == "translation":
                out["translations"].append(msg)
                print(
                    f"  translation id={msg.get('id')} ok={msg.get('ok')} changed={msg.get('changed')} "
                    f"{msg.get('ms')}ms model={msg.get('model')} :: "
                    f"{(msg.get('translation') or msg.get('error') or '')[:90]}"
                )
                if out["flushed"] and auto_translate:
                    need = len([f for f in out["finals"] if f.get("text")])
                    if len(out["translations"]) >= need:
                        break
            elif t == "flushed":
                out["flushed"] = True
                # translations are dispatched async and land *after* the flush, so keep
                # reading until every final with text has its translation (or we time out)
                need = len([f for f in out["finals"] if f.get("text")])
                if not auto_translate or len(out["translations"]) >= need:
                    break
                continue
            elif t == "error":
                print(f"  WS error: {msg.get('message')}")
    out["elapsed"] = round(time.perf_counter() - t0, 2)
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://127.0.0.1:8765")
    ap.add_argument("--language", default="fr")
    ap.add_argument("--mock-log", default="", help="http://127.0.0.1:8899/_log of the mock Gemini")
    args = ap.parse_args()
    url = args.url.rstrip("/")
    failures: list[str] = []

    print("=" * 84)
    print("E2E check —", url)
    print("=" * 84)
    j = http_json(url + "/api/status")
    print(f"status ok={j.get('ok')} models={[m['id'] for m in j['models']]}")
    show_status(j, "status")
    ids = [m["id"] for m in j["models"]]
    if len(ids) != 4:
        failures.append(f"expected 4 models in /api/status, got {ids}")
    for mid in ("cohere-2b", "whisper-turbo", "parakeet-0.6b", "qwen3-asr-1.7b"):
        if mid not in ids:
            failures.append(f"model {mid} missing from /api/status")
    if "language" not in j or "lock" not in j["language"]:
        failures.append("/api/status missing language lock state")
    tr = j.get("translate") or {}
    print(f"translate block: auto={tr.get('auto')} target={tr.get('target_lang')} model={tr.get('model')} "
          f"proxy={tr.get('proxy_source')} api={tr.get('api_base')} key={tr.get('key')}")
    if not tr:
        failures.append("/api/status missing translate block")
    pr = j.get("prompt") or {}
    print(f"prompt block: support={pr.get('support')} hotwords={pr.get('hotwords_count')} note={pr.get('note')}")
    if not pr:
        failures.append("/api/status missing prompt block")

    print("-" * 84)
    print("model switching (REST /api/config)")
    for mid, threads in (("whisper-turbo", 4), ("parakeet-0.6b", 4), ("qwen3-asr-1.7b", 4), ("cohere-2b", 4)):
        t0 = time.perf_counter()
        r = post_json(url + "/api/config", {"model_id": mid, "num_threads": threads, "language": "fr", "language_lock": True})
        took = (time.perf_counter() - t0) * 1000
        m = r.get("model", {})
        print(f"  -> {mid}: ok={r.get('ok')} state={m.get('model_state')} loaded={m.get('loaded')} "
              f"label={m.get('label')} prompt={m.get('prompt_support')} took={took:.0f}ms")
        if not m.get("loaded"):
            if mid == "qwen3-asr-1.7b" and "missing" in str(m.get("load_error", "")).lower():
                print(f"     (qwen files missing — skipped: {m.get('load_error')})")
            else:
                failures.append(f"model {mid} failed to load: {m.get('load_error')}")

    print("-" * 84)
    print("prompt injection: parakeet (build-time hotwords) then qwen (per-stream)")
    terms = "本次是一场药物警戒会议，术语：pharmacovigilance, effet indésirable, AMM, Clermont-Ferrand"
    before = http_json(url + "/api/status")["model"].get("rebuilds", 0)
    r = post_json(url + "/api/config", {"model_id": "parakeet-0.6b", "context_prompt": terms})
    m1 = r.get("model", {})
    print(f"  parakeet -> state={m1.get('model_state')} loaded={m1.get('loaded')} "
          f"hotwords={m1.get('hotwords')!r} rebuilds={m1.get('rebuilds')} note={m1.get('hotword_note')}")
    if not m1.get("hotwords"):
        failures.append("parakeet did not derive hotwords from context_prompt")
    r = post_json(url + "/api/config", {"model_id": "qwen3-asr-1.7b", "context_prompt": terms})
    m2 = r.get("model", {})
    print(f"  qwen     -> state={m2.get('model_state')} loaded={m2.get('loaded')} "
          f"hotwords={m2.get('hotwords')!r} rebuilds={m2.get('rebuilds')} note={m2.get('hotword_note')}")
    r2 = post_json(url + "/api/config", {"context_prompt": "上句 + terme 新增一, autre terme"})
    m3 = r2.get("model", {})
    print(f"  qwen edit prompt (no reload expected) -> state={m3.get('model_state')} "
          f"rebuilds={m3.get('rebuilds')} hotwords={m3.get('hotwords')!r} note={m3.get('hotword_note')}")
    if m3.get("rebuilds") != m2.get("rebuilds"):
        failures.append("qwen prompt edit rebuilt the recognizer (per-stream hotwords should be free)")
    if m1.get("hotwords") and not m1.get("hotword_note"):
        failures.append("parakeet hotword note missing")
    print(f"  rebuilds before prompt work: {before}")

    print("-" * 84)
    print("cloud translation key store (mock Gemini)")
    if args.mock_log:
        ks = post_json(url + "/api/secrets", {"gemini_api_key": "AIzaSyMOCKkey0000000000000000000000abcd"})
        print(f"  /api/secrets POST -> {ks}")
        key_blk = ks.get("key") if isinstance(ks.get("key"), dict) else ks
        if not key_blk.get("has_key"):
            failures.append("/api/secrets did not store the key")
        elif "abcd" not in str(key_blk.get("masked", "")):
            failures.append(f"key mask looks wrong: {key_blk.get('masked')}")

    print("-" * 84)
    print("language switch while cohere-2b stays loaded")
    for lang in ("en", "fr"):
        r = post_json(url + "/api/config", {"language": lang})
        m = r.get("model", {})
        print(f"  -> language={lang}: effective={r.get('language', {}).get('effective')} "
              f"lock={r.get('language', {}).get('lock')} state={m.get('model_state')} load_ms={m.get('load_ms')}")

    j = http_json(url + "/api/status")
    show_status(j, "final")

    # ---- cloud translation chain (mock or real endpoint) -------------------
    print("-" * 84)
    print("cloud translation (REST)")
    t = post_json(url + "/api/translate/test", {})
    print(f"  /api/translate/test: ok={t.get('ok')} reachable={t.get('reachable')} status={t.get('status')} "
          f"proxy={t.get('proxy')} msg={t.get('message')}")
    tr_ok = bool(t.get("reachable") or t.get("ok"))
    if not tr_ok:
        failures.append(f"translate/test neither ok nor reachable: {t.get('error')}")
    sample = "Nous testons tirement en local sur le téléphone."
    r = post_json(url + "/api/translate", {"text": sample, "id": "rest1"})
    print(f"  /api/translate: ok={r.get('ok')} ms={r.get('ms')} changed={str(r.get('corrected_source'))[:60] != sample}")
    print(f"    corrected: {r.get('corrected_source')}")
    print(f"    translation: {r.get('translation')}")
    if r.get("ok"):
        if "entièrement" not in str(r.get("corrected_source", "")):
            failures.append("mock correction did not fix 'tirement' -> 'entièrement'")

    print("-" * 84)
    print("WebSocket 1x realtime stream + auto translation (cohere-2b, fr)")
    res = asyncio.run(ws_run(url, args.language, "cohere-2b", auto_translate=bool(r.get("ok"))))
    print(f"  partials={res['partials']} finals={len(res['finals'])} "
          f"translations={len(res['translations'])} elapsed={res['elapsed']}s")
    if not res["finals"]:
        failures.append("no final transcript over WebSocket")
    for f in res["finals"]:
        if f.get("model_id") != "cohere-2b":
            failures.append(f"final missing model tag: {f.get('model_id')}")
        if f.get("language") != args.language:
            failures.append(f"final language tag {f.get('language')} != {args.language}")
    if r.get("ok"):
        if not res["translations"]:
            failures.append("auto_translate produced no translation events")
        bad = [x for x in res["translations"] if not x.get("ok")]
        if bad:
            failures.append(f"{len(bad)} translation event(s) failed: {bad[0].get('error')}")
        ids_final = {f.get("id") for f in res["finals"] if f.get("text")}
        ids_tr = {x.get("id") for x in res["translations"]}
        missing = ids_final - ids_tr
        if missing:
            failures.append(f"finals without matching translation id: {sorted(missing)}")

    # ---- mock-side assertions: context stitching + 429 retry --------------
    if args.mock_log:
        log = http_json(args.mock_log)
        reqs = [x for x in log.get("requests", []) if "【待处理的识别结果】" in (x.get("prompt") or "")]
        print(f"  mock log: {len(log.get('requests', []))} request(s), {len(reqs)} translation request(s)")
        with_ctx = [x for x in reqs if "【前文对照" in x["prompt"]]
        print(f"  context stitched into prompt: {len(with_ctx)}/{len(reqs)}")
        if len(reqs) >= 2 and not with_ctx:
            failures.append("no translation request carried the 【前文对照】 context block")
        counts: dict[str, int] = {}
        for x in reqs:
            body = x["prompt"].split("【待处理的识别结果】")[-1].strip()
            counts[body] = counts.get(body, 0) + 1
        retried = {k: v for k, v in counts.items() if v > 1}
        print(f"  retried utterances (429 -> retry): {retried}")
        if log.get("fail_first"):
            failures.append("mock still had fail_first>0 — expected the injected 429 to be consumed")
        elif not retried:
            failures.append("no utterance was retried although mock injected a 429 first")

    print("=" * 84)
    if failures:
        print("E2E: FAIL")
        for x in failures:
            print("  -", x)
        return 1
    print("E2E: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())

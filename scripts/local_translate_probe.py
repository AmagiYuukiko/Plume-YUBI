#!/usr/bin/env python
"""本地离线翻译（OPUS-MT via Argos/CTranslate2）法语→中文质量与速度探测。

用法：
    python scripts/local_translate_probe.py
"""
from __future__ import annotations

import time

SAMPLES = {
    "demo": (
        "Bonjour et bienvenue dans cet atelier de transcription. "
        "Nous testons aujourd'hui la reconnaissance vocale en français, "
        "tirement en local, sur le processeur du téléphone. "
        "La qualité du son reste claire et naturelle."
    ),
    "terms": (
        "Bonjour à toutes et à tous. Cette réunion de pharmacovigilance se tient à Clermont-Ferrand. "
        "Nous évaluons Sherpa ONNX sur un Qualcomm Snapdragon 8 Elite, avec un pipeline entièrement local. "
        "Nous parlerons aussi de l'effet indésirable rare et du dossier d'AMM déposé en mars."
    ),
    "short": "Le dossier d'AMM a été déposé en mars.",
}


def main() -> int:
    import argostranslate.package as pkg
    from argostranslate import translate

    print("[1] 更新包索引 ...")
    t0 = time.time()
    try:
        pkg.update_package_index()
        print(f"    ok {time.time() - t0:.1f}s")
    except Exception as exc:  # noqa: BLE001
        print(f"    索引更新失败: {exc}")
        return 2

    available = pkg.get_available_packages()
    print(f"[2] 可用包 {len(available)} 个")
    targets = [p for p in available if p.from_code == "fr" and p.to_code in ("zh", "en")]
    for p in targets[:10]:
        size = getattr(p, "package_size", None) or getattr(p, "size", None) or 0
        extra = f"{size / 1048576:.1f} MB" if size else "size?"
        print(f"    {p.from_code}->{p.to_code}  {p.package_version}  {extra}")

    fr_zh = [p for p in targets if p.to_code == "zh"]
    if not fr_zh:
        print("    没有 fr->zh 包，尝试 fr->en 再 en->zh 中转")
        return 3

    p = fr_zh[0]
    print(f"[3] 下载并安装 {p.from_code}->{p.to_code} ...")
    t0 = time.time()
    path = p.download()
    pkg.install_from_path(path)
    installed = [x for x in pkg.get_installed_packages() if x.from_code == "fr" and x.to_code == "zh"]
    print(f"    ok {time.time() - t0:.1f}s  installed={len(installed)}")

    print("[4] 翻译测试")
    for name, text in SAMPLES.items():
        t0 = time.time()
        out = translate.translate(text, "fr", "zh")
        ms = (time.time() - t0) * 1000
        chars = len(text)
        print(f"\n  --- {name} ({chars} chars, {ms:.0f} ms, {chars / (ms / 1000):.1f} char/s)")
        print(f"  FR: {text}")
        print(f"  ZH: {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

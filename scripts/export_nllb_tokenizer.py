#!/usr/bin/env python
"""把 NLLB 的 tokenizer.json 压成 Android 端友好的两个纯文本表。

tokenizer.json 有 16.5 MB，用 Kotlin 手写 JSON 解析器读它会生成几十万个 Map，内存和耗时都不划算。
这里导成：
  nllb_vocab.txt   每行 "<id>\\t<piece>"
  nllb_merges.txt  每行 "<left> <right>"，行号即合并优先级
  nllb_meta.txt    unk/bos/eos/pad 等特殊 id

用法：python scripts/export_nllb_tokenizer.py models/nllb-600m-fp32 models/onnx/nllb-600m
"""
from __future__ import annotations

import json
import os
import sys


def main() -> int:
    src = sys.argv[1]
    dst = sys.argv[2]
    os.makedirs(dst, exist_ok=True)
    with open(os.path.join(src, "tokenizer.json"), encoding="utf-8") as f:
        tj = json.load(f)

    model = tj["model"]
    vocab: dict[str, int] = model["vocab"]
    merges: list[str] = model.get("merges", [])
    print(f"vocab={len(vocab)} merges={len(merges)} type={model.get('type')}")

    pairs = sorted(vocab.items(), key=lambda kv: kv[1])
    with open(os.path.join(dst, "nllb_vocab.txt"), "w", encoding="utf-8", newline="\n") as f:
        for tok, idx in pairs:
            f.write(f"{idx}\t{tok}\n")

    with open(os.path.join(dst, "nllb_merges.txt"), "w", encoding="utf-8", newline="\n") as f:
        for m in merges:
            if isinstance(m, list):
                f.write(f"{m[0]} {m[1]}\n")
            else:
                f.write(f"{m}\n")

    added = tj.get("added_tokens", [])
    specials = []
    for a in added:
        specials.append({"id": a["id"], "content": a["content"], "special": bool(a.get("special"))})
    meta = {
        "unk": vocab.get("<unk>", 2),
        "bos": vocab.get("<s>", 0),
        "eos": vocab.get("</s>", 2),
        "pad": vocab.get("<pad>", 1),
        "add_prefix_space": True,
        "special_count": len(specials),
    }
    with open(os.path.join(dst, "nllb_meta.txt"), "w", encoding="utf-8", newline="\n") as f:
        for k, v in meta.items():
            f.write(f"{k}={v}\n")
    for p in ("nllb_vocab.txt", "nllb_merges.txt", "nllb_meta.txt"):
        full = os.path.join(dst, p)
        print(f"  {p:20s} {os.path.getsize(full) / 1048576:6.1f} MB")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

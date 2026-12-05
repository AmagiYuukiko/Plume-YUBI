#!/usr/bin/env python
"""把 Marian/OPUS-MT 的 sentencepiece 模型（source.spm / target.spm）导出成 JSON。

Android 端没有 sentencepiece 的原生绑定，用这份 JSON + Kotlin 侧 unigram 分词器代替。

**关键：两套 id 空间**
----------------------
Marian 的 `.spm` 里 piece 的 id（0..31999）和模型实际使用的 id（来自 `vocab.json`，
0..vocab_size-1，fr→en 是 59514、en→zh 是 65001）**不是同一个空间**——实测只有 2 个
位置碰巧相同。模型的 embedding 是按 `vocab.json` 排的，所以喂进去的必须是 vocab id。

例：`▁Bonjour` 的 sp id 是 4252，但 vocab id 是 8703；HF 的 MarianTokenizer 给的是 8703。
早期版本直接用了 sp id，导致端侧 OPUS 输出全是乱码（`日和宣传和1991菲窒`）而 PC 用 HF
tokenizer 一切正常——差异就在这里。

所以每个 piece 额外导出 `v`（vocab id）。没有对应 vocab 项的 piece（`<s>`、`|` 这类）
回落到 sp id，并在 `n_vocab` 里声明总空间大小，供 Kotlin 建反查表。

用法：
    python scripts/export_spm_json.py models/onnx/opus-fr-en
    python scripts/export_spm_json.py models/onnx/opus-en-zh
输出：<dir>/spm_source.json、<dir>/spm_target.json
"""
from __future__ import annotations

import json
import os
import sys

import sentencepiece as spm


def decoder_start(dir_path: str) -> int:
    """Marian 的 decoder 起始 token。

    SP 自己的 `pad_id()` 在 Marian 的 target.spm 里是 -1，用它会崩；
    config.json 里明确写着 `decoder_start_token_id`（fr-en 是 59513、en-zh 是 65000）。
    导出目录通常只有 onnx/spm，没有 config.json，所以依次找：
      ① <dir>/mt_meta.json（`scripts/export_onnx_mt.py` 写的）
      ② <dir>/config.json
      ③ models/<同名的原始 HF 目录>/config.json
    """
    meta = os.path.join(dir_path, "mt_meta.json")
    if os.path.exists(meta):
        with open(meta, encoding="utf-8") as f:
            v = json.load(f).get("decoder_start_token_id")
        if isinstance(v, int) and v >= 0:
            return v

    candidates = [os.path.join(dir_path, "config.json")]
    name = os.path.basename(os.path.normpath(dir_path))
    root = os.path.dirname(os.path.dirname(os.path.normpath(dir_path)))
    candidates.append(os.path.join(root, name, "config.json"))
    for cfg in candidates:
        if not os.path.exists(cfg):
            continue
        with open(cfg, encoding="utf-8") as f:
            blob = json.load(f)
        for key in ("decoder_start_token_id", "pad_token_id"):
            v = blob.get(key)
            if isinstance(v, int) and v >= 0:
                return v
    return -1


def load_vocab(path: str) -> dict[str, int]:
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as f:
        blob = json.load(f)
    # vocab.json 是 {"piece": id}
    return {k: int(v) for k, v in blob.items()}


def dump(model_path: str, out_path: str, pad_override: int, vocab: dict[str, int]) -> None:
    sp = spm.SentencePieceProcessor()
    sp.Load(model_path)
    pieces = []
    mapped = missing = 0
    for i in range(sp.GetPieceSize()):
        p = sp.IdToPiece(i)
        vid = vocab.get(p)
        if vid is None:
            # 没在 vocab.json 里的 piece（`<s>`、`|` 这类）标 -1：
            # 端侧遇到就输出 unk，绝不能拿 sp 下标兜底——那会和真实 vocab id 撞车，
            # 让 decoder 输出被映射到错误的 piece（表现为解码时凭空少字）。
            vid = -1
            missing += 1
        else:
            mapped += 1
        pieces.append({"p": p, "s": round(float(sp.GetScore(i)), 4), "v": int(vid)})

    pad = int(sp.pad_id())
    if pad < 0 and pad_override >= 0:
        pad = pad_override
    # 特殊符号也必须换成 vocab 空间的 id：Marian 的 `</s>` 在 vocab.json 里是 0，
    # 而 sentencepiece 里是 2；喂错就会在句尾塞一个「合法但无意义」的 token。
    unk = int(vocab.get("<unk>", sp.unk_id()))
    bos = int(vocab.get("<s>", sp.bos_id()))
    eos = int(vocab.get("</s>", sp.eos_id()))
    blob = {
        "size": len(pieces),
        "n_vocab": max([len(vocab)] + [p["v"] + 1 for p in pieces]),
        "unk": unk,
        "bos": bos,
        "eos": eos,
        "pad": pad,
        # Marian 的 SP 模型固定用这些预处理设置；旧版 python 绑定没有对应 getter，直接写常量。
        "add_dummy_prefix": True,
        "remove_extra_whitespaces": True,
        "escape_whitespace": True,
        "pieces": pieces,
    }
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(blob, f, ensure_ascii=False)
    mb = len(json.dumps(blob, ensure_ascii=False)) / 1048576
    print(f"{out_path}  pieces={len(pieces)} (vocab-mapped {mapped}, fallback {missing})  "
          f"n_vocab={blob['n_vocab']}  pad={pad}  {mb:.1f} MB json")


def main() -> int:
    d = sys.argv[1]
    pad = decoder_start(d)
    vocab = load_vocab(os.path.join(d, "vocab.json"))
    if not vocab:
        print(f"!! {d}/vocab.json 不存在，无法做 id 映射（模型会输出乱码）", file=sys.stderr)
    dump(f"{d}/source.spm", f"{d}/spm_source.json", pad, vocab)
    dump(f"{d}/target.spm", f"{d}/spm_target.json", pad, vocab)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

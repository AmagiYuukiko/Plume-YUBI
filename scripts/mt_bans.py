#!/usr/bin/env python
"""给每个 tokenizer 算一份「字幕标签污染 token」黑名单（PC 与 Kotlin 共用同一规则）。

背景：NLLB / OPUS 的训练数据里混进了 ASS 字幕（`{\\fn黑体\\fs22...}`），
句子快译完时模型有概率转向那套语法：要么无限复读句号，要么吐控制标签。
事后截断只能救半句，正确做法是**在 logits 上直接屏蔽**这批 token，让模型
沿着正常路径走到 EOS。

用法：
    from mt_bans import banned_for
    banned = banned_for(tokenizer)      # set[int]
"""

from __future__ import annotations


def banned_for(tok) -> set[int]:
    """返回该 tokenizer 里所有「字幕控制符」相关 token id。"""
    bad: set[int] = set()
    try:
        vocab = tok.get_vocab()  # Dict[str, int]
    except Exception:
        return bad
    for piece, idx in vocab.items():
        if not piece:
            continue
        if "{" in piece or "}" in piece or "\\" in piece or piece.startswith("fn") or "c&H" in piece:
            bad.add(int(idx))
    return bad

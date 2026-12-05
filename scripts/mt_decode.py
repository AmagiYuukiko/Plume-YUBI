r"""无 KV-cache 的贪心解码器（PC 侧基准，与 Android 端 `cloud/OrtMt.kt` 一一对应）。

为什么需要它：导出的 ONNX 模型是 `use_cache=False` 的「整序列重算」版本，
与 HuggingFace `generate()` 的增量路径在浮点上并不完全一致。en→zh 这一段的
logits 在早期 token 上只差 0.01，一旦走偏就会无限复读句号，或者吐训练数据里
混进来的 ASS 字幕标签（`{\fn黑体\fs22...}`）。

所以解码要带三条硬约束（Kotlin 侧同款）：
  1. 重复惩罚：最近 N 个 token 出现过的，logit ÷ η（为负则 ×η）；
  2. 早停：已输出 > 4 token 且文本以 。/./？/? 结尾；
  3. 污染截断：文本里出现 `{` 立即停，并用 `\{[^{}]*\}` 清洗残留。

这个模块存在的意义是「PC 上跑出来的结果 == 手机上跑出来的结果」，
否则没法判断端侧到底哪里出错。
"""

from __future__ import annotations

import re

import numpy as np

ASS_RE = re.compile(r"\{[^{}]*\}")
PUNCT_END = ("。", ".", "？", "?", "！", "!")


def decode_loop(
    sess,
    hidden: np.ndarray,
    src_mask: np.ndarray,
    start_ids: list[int],
    eos_id: int,
    max_new: int = 64,
    repeat_penalty: float = 1.15,
    repeat_window: int = 8,
    strip=None,
    banned_ids=None,
) -> tuple[list[int], str]:
    """逐 token 贪心解码，返回 (token 列表, 停止原因)。

    banned_ids：直接压到 -inf 的 token（用来堵住 ASS 字幕标签这类污染 token，
    比「等到吐出 `{` 再截断」更彻底 —— 模型会继续把整句译完）。
    """
    seq = list(start_ids)
    out: list[int] = []
    stop = "max"
    banned = np.asarray(sorted(banned_ids), dtype=np.int64) if banned_ids else None
    for _ in range(max_new):
        cur = np.asarray([seq], dtype=np.int64)
        logits = sess.run(
            None,
            {
                "decoder_input_ids": cur,
                "encoder_hidden_states": hidden,
                "encoder_attention_mask": src_mask,
            },
        )[0][0, -1, :].astype(np.float32)

        if banned is not None and banned.size:
            logits[banned] = -1e9

        for t in out[max(0, len(out) - repeat_window):]:
            if 0 <= t < logits.shape[0]:
                logits[t] = logits[t] / repeat_penalty if logits[t] > 0 else logits[t] * repeat_penalty

        best = int(np.argmax(logits))
        if best == eos_id:
            stop = "eos"
            break
        out.append(best)
        seq.append(best)
        if len(out) > 4:
            txt = strip(out) if strip else ""
            if any(txt.endswith(p) for p in PUNCT_END):
                stop = "punct"
                break
            if "{" in txt:
                stop = "ass"
                break
    return out, stop


def banned_pieces(vocab_ids_to_piece, limit: int = 4096) -> set[int]:
    """找出「字幕标签污染」相关的 token id。

    训练数据里混进了 ASS 字幕（`{\\fn黑体\\fs22...}`），模型偶尔会在句尾转向那套语法。
    把这些 piece（含 `{`、`}`、反斜杠、`\\fn`、`c&H`）整类屏蔽，比事后截断干净。
    """
    bad: set[int] = set()
    for i, p in vocab_ids_to_piece():
        if not p:
            continue
        if "{" in p or "}" in p or "\\" in p or p.startswith("fn") or "c&H" in p:
            bad.add(i)
            if len(bad) >= limit:
                break
    return bad


def beam_decode(
    sess,
    hidden: np.ndarray,
    src_mask: np.ndarray,
    start_ids: list[int],
    eos_id: int,
    beams: int = 4,
    max_new: int = 64,
    length_penalty: float = 1.0,
    repeat_penalty: float = 1.15,
    repeat_window: int = 8,
    strip=None,
    banned_ids=None,
) -> tuple[list[int], str]:
    """beam search（batch 内并行跑 beams 条假设）。

    为什么必须 beam：NLLB-600M 用贪心时会在长句中途「自认为说完了」直接 EOS，
    实测 `Le dossier d'AMM ... et nous surveillons un effet indésirable rare.`
    贪心只吐「据说,AMM病例于3月份提交,」；beam=4 给出完整
    「在3月份提交的AMM病例中,我们正在观察到罕见的副作用.」。
    这是模型本身的解码特性（同一输入在 PyTorch `generate(num_beams=1)` 上同样截断），
    与 ONNX 导出、int8 量化都无关。

    返回 (token 列表, 停止原因)，停止原因 ∈ {eos, max, none}。
    """
    import numpy as np

    B = len(hidden)
    enc = np.repeat(hidden, beams, axis=0)
    enc_mask = np.repeat(src_mask, beams, axis=0)

    seqs = [list(start_ids) for _ in range(beams)]
    # 只激活第一条 beam：第一步的 4 条 beam 必须是「同一个前缀的 4 个不同 token」，
    # 否则 4 条 beam 会一模一样地走同一条路，beam search 退化成 greedy（实测过）。
    scores = [0.0] + [-1e9] * (beams - 1)
    finished: list[tuple[float, list[int]]] = []
    banned = np.asarray(sorted(banned_ids), dtype=np.int64) if banned_ids else None
    start_len = len(start_ids)

    for _step in range(max_new):
        ids = np.asarray([s for s in seqs], dtype=np.int64)
        logits = sess.run(
            None,
            {
                "decoder_input_ids": ids,
                "encoder_hidden_states": enc,
                "encoder_attention_mask": enc_mask,
            },
        )[0][:, -1, :].astype(np.float32)  # [beams, V]

        if banned is not None and banned.size:
            logits[:, banned] = -1e9

        for bi, s in enumerate(seqs):
            for t in s[-repeat_window:]:
                if 0 <= t < logits.shape[1]:
                    logits[bi, t] = logits[bi, t] / repeat_penalty if logits[bi, t] > 0 else logits[bi, t] * repeat_penalty

        V = logits.shape[1]
        shifted = logits - logits.max(axis=1, keepdims=True)
        logp = shifted - np.log(np.exp(shifted).sum(axis=1, keepdims=True))
        cand = np.asarray(scores)[:, None] + logp  # [beams, V]

        flat = cand.reshape(-1)
        top = np.argpartition(-flat, min(beams * 2, flat.size - 1))[: beams * 2]
        top = top[np.argsort(-flat[top])]

        new_seqs: list[list[int]] = []
        new_scores: list[float] = []
        for idx in top:
            bi, tid = int(idx // V), int(idx % V)
            sc = float(flat[idx])
            if tid == eos_id:
                finished.append((sc / (len(seqs[bi]) ** length_penalty), list(seqs[bi])))
                continue
            new_seqs.append(seqs[bi] + [tid])
            new_scores.append(sc)
            if len(new_seqs) >= beams:
                break

        if not new_seqs:
            break
        while len(new_seqs) < beams:  # 用最好的那条补齐，避免 batch 形状抖动
            new_seqs.append(list(new_seqs[0]))
            new_scores.append(new_scores[0] - 1e9)
        seqs, scores = new_seqs, new_scores

        # 早停判据（HF `early_stopping="never"` 的近似）：累加 logp 单调递减，
        # 所以活跃 beam 的归一化分数只会更低。最优完成序列一旦超过这个上界就没必要继续。
        if finished:
            best_norm = max(f[0] for f in finished)
            len_now = len(seqs[0])
            upper = max(scores) / (len_now ** length_penalty)
            if best_norm >= upper:
                break

    if finished:
        finished.sort(key=lambda x: -x[0])
        return finished[0][1][start_len:], "eos"
    best = int(np.argmax(scores))
    return seqs[best][start_len:], "max"


CLAUSE_RE = re.compile(r"(?<=[,;:，；：])\s*")


def split_clauses(text: str, min_len: int = 12) -> list[str]:
    """按逗号/分号/冒号把长句切成分句，逐段翻译。

    为什么必须切：NLLB-600M 的贪心在「逗号多、从句长」的句子中途就能自认为说完，
    实测整句只吐 `据说,AMM病例于3月份提交`（后半 `et nous surveillons un effet
    indésirable rare` 整段丢失）；切成两段后 `据悉,AMM的案例于3月份提交` +
    `我们正在观察到罕见的副作用.` 内容全在，而且总耗时几乎不变（每段都短，
    decoder 步数之和接近）。太短的片段（< min_len）不切，避免把 `Oui,` 拆出来。
    """
    parts = [p for p in CLAUSE_RE.split(text) if p and p.strip()]
    if len(parts) <= 1:
        return [text]
    merged: list[str] = []
    for p in parts:
        if merged and len(merged[-1]) < min_len:
            merged[-1] = merged[-1].rstrip() + " " + p.lstrip()
        else:
            merged.append(p)
    return merged or [text]


def clean(text: str) -> str:
    t = ASS_RE.sub("", text)
    i = t.find("{")
    if i >= 0:
        t = t[:i]
    t = t.replace("}", " ")
    t = re.sub(r"\s+", " ", t).strip()
    return t.strip(",，、-").strip()

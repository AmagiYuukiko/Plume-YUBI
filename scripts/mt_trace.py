"""复刻手机端 OrtMt.runStage 的第一步，把 ids / encoder 隐状态 / 首步 logits 打出来，
用来和 Android 的 MT_DBG 行逐项对比。

只做一件事：给定目录和一句原文，打印
    ids=...
    hid len=.. dim=.. v=[...]
    step0 top=[id:logit, ...]

注意：喂给模型的是 **vocab.json 的 id**（pieces[i]["v"]），不是 sentencepiece 的
piece 下标。两套 id 空间不同，用错了输出就是乱码。

用法：
    python scripts/mt_trace.py --dir models/onnx/opus-fr-en --text "Bonjour et bienvenue dans cet atelier de transcription."
"""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
import unicodedata

import numpy as np
import onnxruntime as ort


def load_spm(path: pathlib.Path):
    j = json.loads(path.read_text(encoding="utf-8"))
    pieces = {p["p"]: i for i, p in enumerate(j["pieces"])}
    ids = [p.get("v", i) for i, p in enumerate(j["pieces"])]
    scores = np.array([p["s"] for p in j["pieces"]], dtype=np.float32)
    maxlen = max(len(p) for p in pieces)
    return j, pieces, ids, scores, maxlen


def encode(text: str, spm):
    """完全按 SpmUnigram.encode 的规则：NFKC → 空格换 ▁ → 句首补 ▁ → 最长匹配 → 追加 eos。"""
    j, pieces, ids, scores, maxlen = spm
    t = unicodedata.normalize("NFKC", text).replace("\u00a0", " ").replace("\u3000", " ")
    t = "▁" + t.replace(" ", "▁")
    out: list[int] = []
    i = 0
    unk = j.get("unk", 0)
    while i < len(t):
        best_id, best_len = None, 0
        for L in range(min(maxlen, len(t) - i), 0, -1):
            pid = pieces.get(t[i:i + L])
            if pid is not None:
                best_id, best_len = ids[pid], L
                break
        if best_len == 0:
            out.append(unk)
            i += 1
        else:
            out.append(best_id)
            i += best_len
    out.append(j.get("eos", 2))
    return out, j


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--text", required=True)
    ap.add_argument("--threads", type=int, default=4)
    a = ap.parse_args(argv)

    d = pathlib.Path(a.dir)
    spm = load_spm(d / "spm_source.json")
    ids, meta = encode(a.text, spm)
    print(f"ids={ids} n={len(ids)} nfkc_src={a.text!r}")

    so = ort.SessionOptions()
    so.intra_op_num_threads = a.threads
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    enc = ort.InferenceSession(str(d / "encoder.int8.onnx"), so, providers=["CPUExecutionProvider"])
    dec = ort.InferenceSession(str(d / "decoder.int8.onnx"), so, providers=["CPUExecutionProvider"])

    inp = np.array([ids], dtype=np.int64)
    mask = np.ones_like(inp)
    hidden = enc.run(None, {"input_ids": inp, "attention_mask": mask})[0]
    print(f"hid len={hidden.shape[1]} dim={hidden.shape[2]} v={hidden[0, 0, :3].tolist()}")

    start = int(meta.get("pad", 59513))
    cur = np.array([[start]], dtype=np.int64)
    logits = dec.run(None, {
        "decoder_input_ids": cur,
        "encoder_hidden_states": hidden,
        "encoder_attention_mask": mask,
    })[0]
    lg = logits[0, -1]
    top = np.argsort(-lg)[:3]
    print(f"step0 top={[f'{int(i)}:{lg[i]:.3f}' for i in top]} start={start}")

    tj = json.loads((d / "spm_target.json").read_text(encoding="utf-8"))
    id2p: dict[int, str] = {}
    for i, p in enumerate(tj["pieces"]):
        id2p[p.get("v", i)] = p["p"]
    print("step0 top1 piece =", id2p.get(int(top[0]), f"<{int(top[0])}>"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

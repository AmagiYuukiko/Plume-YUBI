r"""生成端侧 tokenizer 的对拍 fixture（给 Kotlin 单测用）。

用途：Kotlin 侧自己实现了 SentencePiece unigram（`SpmUnigram`）与 NLLB 的
BPE（`NllbBpe`）。这两份实现必须与 Python/transformers 完全一致，否则端侧
译文会莫名其妙地掉词。这里用官方 tokenizer 生成 "句子 -> token id 序列" 的
基准，写进 `android-app/app/src/test/resources/tokenizer_fixtures.json`，
由 `TokenizerFixtureTest` 逐条断言。

用法：
    python scripts/gen_tokenizer_fixtures.py
    python scripts/gen_tokenizer_fixtures.py --kind spm      # 只跑 OPUS 两段
    python scripts/gen_tokenizer_fixtures.py --kind nllb     # 只跑 NLLB
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")
os.environ.setdefault("HF_HUB_OFFLINE", "1")

FR_SENTENCES = [
    "Bonjour et bienvenue dans cet atelier de transcription.",
    "Nous testons aujourd'hui la reconnaissance vocale en français.",
    "Cette réunion de pharmacovigilance se tient à Clermont-Ferrand.",
    "L'effet indésirable rare a été déclaré en mars.",
    "Qualité du son, clarté, naturel : tout est là.",
    "Sherpa-ONNX tourne sur un Snapdragon 8 Elite.",
    "Il a dit : « On verra demain. »",
    "Réunion à 14 h 30 dans la salle 2.",
    "123,45 € pour 3 unités.",
    "Élève, être, où, ça, déjà-vu.",
]

ZH_SENTENCES = [
    "音质仍然清晰而自然。",
    "欢迎来到这个转录工作室。",
    "这次药物警戒会议在克莱蒙费朗举行。",
    "罕见的副作用已在三月上报。",
    "质量、清晰度、自然度，全都在。",
    "Sherpa ONNX 跑在高通骁龙 8 Elite 上。",
    "他说：「明天再看。」",
    "下午 14:30 在 2 号会议室开会。",
    "3 件共 123.45 欧元。",
    "学生、存在、哪里、这个、似曾相识。",
]

EN_SENTENCES = [
    "Hello and welcome to this transcription workshop.",
    "The quality of the sound remains clear and natural.",
    "This pharmacovigilance meeting is held in Clermont-Ferrand.",
    "A rare adverse effect was reported in March.",
]


def fixture_path() -> Path:
    p = ROOT / "android-app" / "app" / "src" / "test" / "resources"
    p.mkdir(parents=True, exist_ok=True)
    return p / "tokenizer_fixtures.json"


def build_spm(kind_dir: str, side: str, texts: list[str]) -> dict:
    """OPUS-MT 的 tokenizer 基准。

    **必须用 vocab.json 的 id，而不是 sentencepiece 的下标**：Marian 的两套 id
    空间只有 2 个位置碰巧相同（`▁Bonjour` sp=4252、vocab=8703）。用 sp id 做基准，
    端侧实现和基准会一起错——单测全绿、真机乱码，这个坑已经踩过一次。

    - source 侧：直接问 HF `MarianTokenizer`（它内部就是 sp 分词 + vocab 映射）。
    - target 侧：HF 的 encode 永远走 source，所以只能自己「sp 分词 → 查 vocab」，
      与 `scripts/export_spm_json.py` 的映射规则一致。
    """
    import json as _json

    import sentencepiece as spm

    d = ROOT / "models" / "onnx" / kind_dir
    vocab_path = d / "vocab.json"
    if not vocab_path.exists():
        raise SystemExit(f"缺少 {vocab_path}（tokenizer 基准需要 vocab.json 做 id 映射）")
    vocab = {k: int(v) for k, v in _json.loads(vocab_path.read_text(encoding="utf-8")).items()}

    if side == "source":
        from transformers import AutoTokenizer

        tok = AutoTokenizer.from_pretrained(str(d))
        rows = []
        for t in texts:
            ids = list(tok(t)["input_ids"])
            rows.append({"text": t, "ids": ids, "roundtrip": tok.decode(ids, skip_special_tokens=True)})
        print(f"  {kind_dir} [source]  vocab={tok.vocab_size}  rows={len(rows)}")
        return {
            "kind": "spm",
            "model": f"onnx/{kind_dir}/source",
            "unk": tok.unk_token_id,
            "bos": tok.bos_token_id,
            "eos": tok.eos_token_id,
            "pad": tok.pad_token_id,
            "rows": rows,
        }

    sp = spm.SentencePieceProcessor()
    sp.LoadFromSerializedProto((d / f"{side}.spm").read_bytes())
    unk = vocab.get("<unk>", sp.unk_id())
    rows = []
    for t in texts:
        sp_ids = sp.encode(t, out_type=int)
        ids = [vocab.get(sp.IdToPiece(i), unk) for i in sp_ids] + [vocab.get("</s>", 0)]
        rows.append({"text": t, "ids": ids, "roundtrip": sp.decode(sp_ids)})
    print(f"  {kind_dir} [{side}]  pieces={sp.get_piece_size()}  rows={len(rows)}")
    return {
        "kind": "spm",
        "model": f"onnx/{kind_dir}/{side}",
        "unk": unk,
        "bos": vocab.get("<s>", -1),
        "eos": vocab.get("</s>", 0),
        "pad": vocab.get("</s>", 0),
        "rows": rows,
    }


def build_nllb(texts_fr: list[str], texts_zh: list[str], texts_en: list[str]) -> dict:
    """NLLB：tokenizer.json -> vocab/merges；这里用官方 NllbTokenizerFast 对拍。"""
    from tokenizers import Tokenizer

    tok_path = ROOT / "models" / "nllb-600m-fp32" / "tokenizer.json"
    if not tok_path.exists():
        raise SystemExit(f"缺少 {tok_path}")
    tk = Tokenizer.from_file(str(tok_path))
    tk.no_truncation()
    tk.no_padding()

    # NLLB 的 lang token 由 tokenizer.json 里的 added_tokens 提供：fra_Latn / zho_Hans
    def enc(text: str, lang: str | None) -> list[int]:
        if lang:
            return tk.encode(lang, text).ids
        return tk.encode(text).ids

    def dec(ids: list[int]) -> str:
        return tk.decode(ids)

    rows = []
    for lang, texts in (("fra_Latn", texts_fr), ("zho_Hans", texts_zh), ("eng_Latn", texts_en)):
        for t in texts:
            ids = enc(t, lang)
            rows.append(
                {
                    "lang": lang,
                    "text": t,
                    "ids": ids,
                    "roundtrip": dec(ids),
                }
            )
    vocab = tk.get_vocab_size()
    print(f"  nllb tokenizer.json  vocab={vocab}  rows={len(rows)}")
    return {
        "kind": "nllb",
        "model": "nllb-600m-fp32/tokenizer.json",
        "vocab": vocab,
        "rows": rows,
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--kind", choices=["all", "spm", "nllb"], default="all")
    args = ap.parse_args()

    out: dict = {"spm": {}, "nllb": None}

    if args.kind in ("all", "spm"):
        print("[OPUS-MT fr-en]")
        out["spm"]["fr"] = build_spm("opus-fr-en", "source", FR_SENTENCES)
        print("[OPUS-MT en-zh]")
        out["spm"]["en"] = build_spm("opus-en-zh", "source", EN_SENTENCES)
        out["spm"]["zh"] = build_spm("opus-en-zh", "target", ZH_SENTENCES)
        # 单测要读的词表也顺带刷新（它们必须与 models/onnx 下的一致）
        res = fixture_path().parent
        for src, dst in (
            ("opus-fr-en/spm_source.json", "spm_source.json"),
            ("opus-en-zh/spm_target.json", "spm_target.json"),
            ("opus-en-zh/spm_source.json", "spm_en_source.json"),
        ):
            data = (ROOT / "models" / "onnx" / src).read_bytes()
            (res / dst).write_bytes(data)
            print(f"  刷新 {dst} ({len(data)/1024:.0f} KB)")

    if args.kind in ("all", "nllb"):
        print("[NLLB-600M]")
        out["nllb"] = build_nllb(FR_SENTENCES, ZH_SENTENCES, EN_SENTENCES)

    path = fixture_path()
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"\n写入 {path}  ({path.stat().st_size/1024:.1f} KB)")


if __name__ == "__main__":
    main()

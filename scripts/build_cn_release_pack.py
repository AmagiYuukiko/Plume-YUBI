#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Plume-语笔 国内发行离线模型包构建器（纯 Python 3 标准库）。

生成 `.yubipack` v1（标准 ZIP + ZIP_STORED + 根目录 yubipack.json + SHA-256 清单），
并组装可直接上传网盘的整套交付目录：

    dist/cn-release-v<版本>/
    ├── 【先看我】手机安装与使用图文说明书.html
    ├── 1_安装包/<apk> + .sha256
    ├── 2_离线模型包/*.yubipack
    ├── THIRD_PARTY_LICENSES.txt
    ├── SHA256SUMS.txt
    └── 网盘目录说明.txt

用法示例：
    python3 scripts/build_cn_release_pack.py --models-dir ./models --apk dist/语笔.apk
    python3 scripts/build_cn_release_pack.py --demo-fixtures --out-dir /tmp/yubi-demo
    python3 scripts/build_cn_release_pack.py --verify dist/.../2_离线模型包/A档_*.yubipack

商用合规：默认绝不打包 NLLB-200（CC BY-NC 4.0）。只有显式传入
`--allow-non-commercial-nllb` 才会额外生成一个 `commercialSafe: false` 的个人测试包。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
import zipfile
from dataclasses import dataclass
from datetime import date
from pathlib import Path, PurePosixPath
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

# ---------------------------------------------------------------------------
# 常量与模型定义（与 ModelSpecs.kt / OrtMt.kt / MODEL_LICENSES.md 严格对齐）
# ---------------------------------------------------------------------------

FORMAT_VERSION = 1
MANIFEST_NAME = "yubipack.json"

#: 需要写入 checksums 的关键模型文件后缀（小写比较）
CHECKSUM_SUFFIXES = {".onnx", ".data", ".txt", ".bin", ".json", ".spm", ".model"}

#: 打包时无条件跳过的垃圾文件 / 目录
JUNK_FILES = {".DS_Store", "Thumbs.db", "desktop.ini"}
JUNK_DIRS = {"__MACOSX", ".git", ".idea"}

#: 商用红线：这些路径永远不进商用包
NLLB_MARKERS = ("nllb", "nllb-600m", "local-nllb")

APK_DEBUG_MARKERS = (b"Android Debug", b"CN=Android Debug")


@dataclass(frozen=True)
class ModelDef:
    id: str
    label: str
    kind: str  # "asr" | "mt"
    license: str
    unpacked_mb: int
    ram_mb: int
    #: 候选目录名（相对 models 根目录，ASR 用）；mt 为 None
    dir_names: Tuple[str, ...] = ()
    #: 必需文件；以 "/" 结尾表示目录
    required: Tuple[str, ...] = ()
    #: 商用说明（写进总报告）
    commercial_note: str = ""


MODELS: Dict[str, ModelDef] = {
    "canary-180m": ModelDef(
        id="canary-180m",
        label="NVIDIA Canary 180M Flash INT8",
        kind="asr",
        license="CC BY 4.0 (NVIDIA)",
        unpacked_mb=200,
        ram_mb=480,
        dir_names=("sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8",),
        required=("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"),
        commercial_note="CC BY 4.0，可商用，必须署名 NVIDIA 并注明 INT8 量化修改。",
    ),
    "zipformer-stream": ModelDef(
        id="zipformer-stream",
        label="Zipformer Bilingual Streaming INT8（中英）",
        kind="asr",
        license="Apache-2.0",
        unpacked_mb=210,
        ram_mb=350,
        dir_names=("sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20",),
        required=(
            "encoder-epoch-99-avg-1.int8.onnx",
            "decoder-epoch-99-avg-1.int8.onnx",
            "joiner-epoch-99-avg-1.int8.onnx",
            "tokens.txt",
        ),
        commercial_note="Apache-2.0，保留声明即可。",
    ),
    "qwen3-asr": ModelDef(
        id="qwen3-asr",
        label="Qwen3-ASR 0.6B INT8",
        kind="asr",
        license="Apache-2.0",
        unpacked_mb=900,
        ram_mb=1700,
        dir_names=(
            "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25",
            "sherpa-onnx-qwen3-asr-1.7B-int8",
        ),
        required=("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer/"),
        commercial_note="Apache-2.0，可商用，保留声明并注明量化修改。",
    ),
    "whisper-turbo": ModelDef(
        id="whisper-turbo",
        label="Whisper Large-v3-Turbo INT8",
        kind="asr",
        license="MIT (parent Apache-2.0)",
        unpacked_mb=680,
        ram_mb=1700,
        dir_names=("sherpa-onnx-whisper-turbo",),
        required=("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"),
        commercial_note="MIT / 父模型 Apache-2.0，保留声明即可。",
    ),
    "cohere-2b": ModelDef(
        id="cohere-2b",
        label="Cohere Transcribe 2B INT8",
        kind="asr",
        license="Apache-2.0",
        unpacked_mb=2900,
        ram_mb=3500,
        dir_names=("sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01",),
        required=(
            "encoder.int8.onnx",
            "encoder.int8.onnx.data",
            "decoder.int8.onnx",
            "tokens.txt",
        ),
        commercial_note="Apache-2.0（上游为 gated），可商用，分发前复核上游条款。",
    ),
    "local-opus": ModelDef(
        id="local-opus",
        label="OPUS-MT 法→中离线翻译（fr→en→zh）",
        kind="mt",
        license="CC BY 4.0 (Helsinki-NLP)",
        unpacked_mb=282,
        ram_mb=600,
        commercial_note="CC BY 4.0，可商用，必须署名 Helsinki-NLP / OPUS-MT。",
    ),
    "local-nllb": ModelDef(
        id="local-nllb",
        label="NLLB-200 distilled 600M INT8（非商用）",
        kind="mt",
        license="CC BY-NC 4.0 (Meta) — 不可商用",
        unpacked_mb=1100,
        ram_mb=2400,
        commercial_note="CC BY-NC 4.0 非商用，禁止进入任何商用发行包。",
    ),
}

#: 两个 OPUS 级联子目录（相对 models 根目录）
OPUS_STAGES = ("onnx/opus-fr-en", "onnx/opus-en-zh")


@dataclass(frozen=True)
class PackDef:
    key: str
    filename: str
    pack_id: str
    pack_name: str
    tier: str
    min_ram_gb: int
    recommended_ram_gb: int
    description: str
    model_ids: Tuple[str, ...]
    commercial_safe: bool = True


PACKS: Tuple[PackDef, ...] = (
    PackDef(
        key="tier-a",
        filename="A档_轻量省电包_6G以上手机适用.yubipack",
        pack_id="cn-tier-a-light",
        pack_name="A档·轻量省电包（6G以上手机适用）",
        tier="A",
        min_ram_gb=6,
        recommended_ram_gb=6,
        description="Canary-180M 四语转写 + Zipformer 中英流式 + OPUS-MT 法中翻译；体积小、内存低，适合 6GB 机型与长时间录音。",
        model_ids=("canary-180m", "zipformer-stream", "local-opus"),
    ),
    PackDef(
        key="tier-b",
        filename="B档_均衡主力包_8G以上手机推荐.yubipack",
        pack_id="cn-tier-b-balanced",
        pack_name="B档·均衡主力包（8G以上手机推荐）",
        tier="B",
        min_ram_gb=8,
        recommended_ram_gb=8,
        description="Qwen3-ASR 0.6B 多语热词转写 + OPUS-MT 法中离线翻译；主流安卓机的均衡之选。",
        model_ids=("qwen3-asr", "local-opus"),
    ),
    PackDef(
        key="tier-c",
        filename="C档_旗舰精听包_12G以上旗舰专享.yubipack",
        pack_id="cn-tier-c-flagship",
        pack_name="C档·旗舰精听包（12G以上旗舰专享）",
        tier="C",
        min_ram_gb=12,
        recommended_ram_gb=12,
        description="Cohere-2B 法语最高精转写 + Whisper-Turbo 99 语精修；内存占用大，仅建议 12GB 以上旗舰机。",
        model_ids=("cohere-2b", "whisper-turbo"),
    ),
    PackDef(
        key="single-canary",
        filename="单包_Canary轻量法欧语.yubipack",
        pack_id="cn-single-canary",
        pack_name="单包·Canary 轻量法欧语（fr/en/es/de）",
        tier="A",
        min_ram_gb=4,
        recommended_ram_gb=4,
        description="只含 NVIDIA Canary 180M Flash，四语可锁定，最省内存。",
        model_ids=("canary-180m",),
    ),
    PackDef(
        key="single-zipformer",
        filename="单包_Zipformer中英流式.yubipack",
        pack_id="cn-single-zipformer",
        pack_name="单包·Zipformer 中英流式",
        tier="A",
        min_ram_gb=4,
        recommended_ram_gb=4,
        description="只含 Zipformer 中英双语流式模型，约 0.2 秒首字。",
        model_ids=("zipformer-stream",),
    ),
    PackDef(
        key="single-qwen",
        filename="单包_Qwen3多语热词.yubipack",
        pack_id="cn-single-qwen3",
        pack_name="单包·Qwen3-ASR 多语热词",
        tier="B",
        min_ram_gb=8,
        recommended_ram_gb=8,
        description="只含 Qwen3-ASR 0.6B，支持本地热词提示词。",
        model_ids=("qwen3-asr",),
    ),
    PackDef(
        key="single-whisper",
        filename="单包_Whisper99语精修.yubipack",
        pack_id="cn-single-whisper",
        pack_name="单包·Whisper Turbo 99 语精修",
        tier="C",
        min_ram_gb=8,
        recommended_ram_gb=8,
        description="只含 Whisper Large-v3-Turbo，99 语种，适合事后精修。",
        model_ids=("whisper-turbo",),
    ),
    PackDef(
        key="single-cohere",
        filename="单包_Cohere2B旗舰高精.yubipack",
        pack_id="cn-single-cohere",
        pack_name="单包·Cohere 2B 旗舰高精",
        tier="C",
        min_ram_gb=12,
        recommended_ram_gb=12,
        description="只含 Cohere Transcribe 2B，法语准确度最高，需指定语言。",
        model_ids=("cohere-2b",),
    ),
    PackDef(
        key="single-opus",
        filename="单包_OPUS法中离线翻译.yubipack",
        pack_id="cn-single-opus",
        pack_name="单包·OPUS-MT 法中离线翻译",
        tier="A",
        min_ram_gb=6,
        recommended_ram_gb=6,
        description="只含 OPUS-MT fr→en→zh 两段级联，282MB 纯离线翻译。",
        model_ids=("local-opus",),
    ),
)

NLLB_PACK = PackDef(
    key="single-nllb-personal",
    filename="单包_NLLB多语翻译_仅个人测试_禁止商用.yubipack",
    pack_id="cn-single-nllb",
    pack_name="单包·NLLB-600M 多语翻译（仅个人测试，禁止商用）",
    tier="personal",
    min_ram_gb=12,
    recommended_ram_gb=12,
    description="NLLB-200 为 CC BY-NC 4.0 非商用许可，仅限个人学习测试，严禁随商品销售或商业分发。",
    model_ids=("local-nllb",),
    commercial_safe=False,
)

PACK_BY_KEY = {p.key: p for p in PACKS}


# ---------------------------------------------------------------------------
# 通用小工具
# ---------------------------------------------------------------------------


def sha256_file(path: Path, chunk: int = 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            block = fh.read(chunk)
            if not block:
                break
            h.update(block)
    return h.hexdigest()


def human_size(num_bytes: int) -> str:
    if num_bytes >= 1024 ** 3:
        return f"{num_bytes / (1024 ** 3):.2f} GB"
    if num_bytes >= 1024 ** 2:
        return f"{num_bytes / (1024 ** 2):.1f} MB"
    if num_bytes >= 1024:
        return f"{num_bytes / 1024:.1f} KB"
    return f"{num_bytes} B"


def safe_arcname(name: str) -> str:
    """校验并归一化 ZIP 内路径；拒绝绝对路径、盘符、`.` / `..` 与反斜杠。"""
    if not name or "\x00" in name:
        raise ValueError(f"非法 ZIP 路径: {name!r}")
    if "\\" in name:
        raise ValueError(f"ZIP 路径必须使用 '/' 分隔: {name!r}")
    if name.startswith("/"):
        raise ValueError(f"ZIP 路径不能是绝对路径: {name!r}")
    parts = PurePosixPath(name).parts
    if not parts:
        raise ValueError(f"空 ZIP 路径: {name!r}")
    for part in parts:
        if part in ("", ".", ".."):
            raise ValueError(f"ZIP 路径包含危险片段: {name!r}")
        if ":" in part:
            raise ValueError(f"ZIP 路径包含盘符或冒号: {name!r}")
    return "/".join(parts)


def is_nllb_path(name: str) -> bool:
    low = name.replace("\\", "/").lower()
    return any(marker in low for marker in NLLB_MARKERS)


def _iter_model_files(root: Path) -> Iterable[Path]:
    for base, dirs, files in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in JUNK_DIRS)
        for fname in sorted(files):
            if fname in JUNK_FILES or fname.endswith(".part"):
                continue
            yield Path(base) / fname


def _missing_required(root: Path, required: Sequence[str]) -> List[str]:
    missing: List[str] = []
    for item in required:
        if item.endswith("/"):
            if not (root / item.rstrip("/")).is_dir():
                missing.append(item)
            continue
        f = root / item
        if not f.is_file() or f.stat().st_size <= 0:
            missing.append(item)
    return missing


def _model_is_complete(models_dir: Path, model: ModelDef) -> Tuple[bool, Optional[Path], List[str]]:
    """返回 (是否完整, 选中的目录, 缺失文件)。"""
    if model.id == "local-opus":
        missing: List[str] = []
        for rel in OPUS_STAGES:
            d = models_dir / rel
            miss = _missing_required(d, ("encoder.int8.onnx",))
            # decoder 两套形态任选其一
            if not (
                (d / "decoder_init.int8.onnx").is_file()
                and (d / "decoder_past.int8.onnx").is_file()
            ) and not (d / "decoder.int8.onnx").is_file():
                miss.append("decoder.int8.onnx 或 decoder_init.int8.onnx + decoder_past.int8.onnx")
            # 分词器两套形态任选其一
            if not (d / "spm_source.bin").is_file() and not (d / "spm_source.json").is_file():
                miss.append("spm_source.bin 或 spm_source.json")
            if not (d / "spm_target.bin").is_file() and not (d / "spm_target.json").is_file():
                miss.append("spm_target.bin 或 spm_target.json")
            for m in miss:
                missing.append(f"{rel}/{m}")
        return (not missing, models_dir / "onnx", missing)

    if model.id == "local-nllb":
        d = models_dir / "onnx/nllb-600m"
        missing = _missing_required(d, ("encoder.int8.onnx",))
        if not (
            (d / "decoder_init.int8.onnx").is_file() and (d / "decoder_past.int8.onnx").is_file()
        ) and not (d / "decoder.int8.onnx").is_file():
            missing.append("decoder.int8.onnx 或 decoder_init.int8.onnx + decoder_past.int8.onnx")
        if not (d / "nllb_tok.bin").is_file():
            for tok in ("nllb_vocab.txt", "nllb_merges.txt", "nllb_meta.txt"):
                if not (d / tok).is_file():
                    missing.append(tok)
        return (not missing, d, missing)

    best_dir: Optional[Path] = None
    best_missing: Optional[List[str]] = None
    for name in model.dir_names:
        d = models_dir / name
        missing = _missing_required(d, model.required)
        if not missing:
            return True, d, []
        if best_missing is None or len(missing) < len(best_missing):
            best_dir, best_missing = d, missing
    return False, best_dir, best_missing or ["模型目录不存在"]


def _model_include_paths(models_dir: Path, model: ModelDef) -> List[Path]:
    if model.id == "local-opus":
        return [models_dir / rel for rel in OPUS_STAGES if (models_dir / rel).is_dir()]
    if model.id == "local-nllb":
        return [models_dir / "onnx/nllb-600m"]
    ok, d, _ = _model_is_complete(models_dir, model)
    return [d] if ok and d else []


def _entry_root_dir(model: ModelDef, models_dir: Path) -> str:
    if model.id in ("local-opus", "local-nllb"):
        return "onnx"
    ok, d, _ = _model_is_complete(models_dir, model)
    if not ok or d is None:
        raise ValueError(f"模型 {model.id} 不完整，无法确定目录名")
    return d.relative_to(models_dir).as_posix()


def _model_label(model: ModelDef, models_dir: Path) -> str:
    """Qwen 有 0.6B / 1.7B 两种权重，标签跟随实际目录，避免误导买家。"""
    if model.id == "qwen3-asr":
        ok, d, _ = _model_is_complete(models_dir, model)
        if ok and d is not None and "1.7b" in d.name.lower():
            return "Qwen3-ASR 1.7B INT8"
        return "Qwen3-ASR 0.6B INT8"
    return model.label


def _entry_file_count(models_dir: Path, model: ModelDef) -> int:
    count = 0
    for p in _model_include_paths(models_dir, model):
        if p.is_dir():
            count += sum(1 for _ in _iter_model_files(p))
        elif p.is_file():
            count += 1
    return count


# ---------------------------------------------------------------------------
# yubipack.json schema 校验（verify / 单测共用）
# ---------------------------------------------------------------------------

MANIFEST_TOP_KEYS = {
    "formatVersion",
    "packId",
    "packName",
    "tier",
    "minRamGb",
    "recommendedRamGb",
    "commercialSafe",
    "createdAt",
    "description",
    "entries",
    "checksums",
}
MANIFEST_ENTRY_KEYS = {
    "kind",
    "id",
    "label",
    "rootDir",
    "unpackedMb",
    "ramMb",
    "license",
    "fileCount",
}
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def validate_manifest(obj: object) -> List[str]:
    """按 docs/CN_DISTRIBUTION_PLAN.md 第 2.2 节校验，返回错误列表（空 = 合规）。"""
    errors: List[str] = []
    if not isinstance(obj, dict):
        return ["yubipack.json 根节点必须是 JSON 对象"]

    missing = MANIFEST_TOP_KEYS - set(obj)
    extra = set(obj) - MANIFEST_TOP_KEYS
    if missing:
        errors.append(f"缺少字段: {', '.join(sorted(missing))}")
    if extra:
        errors.append(f"存在 schema 之外的字段: {', '.join(sorted(extra))}")

    if obj.get("formatVersion") != FORMAT_VERSION:
        errors.append(f"formatVersion 必须为 {FORMAT_VERSION}")

    for key in ("packId", "packName", "tier", "description", "createdAt"):
        if not isinstance(obj.get(key), str) or not str(obj.get(key)).strip():
            errors.append(f"{key} 必须是非空字符串")
    if isinstance(obj.get("tier"), str) and obj["tier"] not in ("A", "B", "C", "personal"):
        errors.append(f"tier 非法: {obj['tier']!r}")

    for key in ("minRamGb", "recommendedRamGb"):
        val = obj.get(key)
        if not isinstance(val, int) or isinstance(val, bool) or val <= 0:
            errors.append(f"{key} 必须是正整数")
    if isinstance(obj.get("minRamGb"), int) and isinstance(obj.get("recommendedRamGb"), int):
        if obj["recommendedRamGb"] < obj["minRamGb"]:
            errors.append("recommendedRamGb 不能小于 minRamGb")

    if not isinstance(obj.get("commercialSafe"), bool):
        errors.append("commercialSafe 必须是布尔值")

    if isinstance(obj.get("createdAt"), str) and not re.match(
        r"^\d{4}-\d{2}-\d{2}$", obj["createdAt"]
    ):
        errors.append("createdAt 必须是 YYYY-MM-DD")

    entries = obj.get("entries")
    if not isinstance(entries, list) or not entries:
        errors.append("entries 必须是非空数组")
        entries = []
    seen_ids = set()
    for idx, entry in enumerate(entries):
        prefix = f"entries[{idx}]"
        if not isinstance(entry, dict):
            errors.append(f"{prefix} 必须是对象")
            continue
        miss = MANIFEST_ENTRY_KEYS - set(entry)
        ext = set(entry) - MANIFEST_ENTRY_KEYS
        if miss:
            errors.append(f"{prefix} 缺少字段: {', '.join(sorted(miss))}")
        if ext:
            errors.append(f"{prefix} 存在多余字段: {', '.join(sorted(ext))}")
        if entry.get("kind") not in ("asr", "mt"):
            errors.append(f"{prefix}.kind 必须是 asr / mt")
        for key in ("id", "label", "rootDir", "license"):
            if not isinstance(entry.get(key), str) or not str(entry.get(key)).strip():
                errors.append(f"{prefix}.{key} 必须是非空字符串")
        for key in ("unpackedMb", "ramMb", "fileCount"):
            val = entry.get(key)
            if not isinstance(val, int) or isinstance(val, bool) or val <= 0:
                errors.append(f"{prefix}.{key} 必须是正整数")
        eid = entry.get("id")
        if isinstance(eid, str):
            if eid in seen_ids:
                errors.append(f"{prefix}.id 重复: {eid}")
            seen_ids.add(eid)
        root = entry.get("rootDir")
        if isinstance(root, str):
            try:
                if safe_arcname(root) != root:
                    errors.append(f"{prefix}.rootDir 必须已归一化")
            except ValueError as exc:
                errors.append(f"{prefix}.rootDir 非法: {exc}")

    checksums = obj.get("checksums")
    if not isinstance(checksums, dict) or not checksums:
        errors.append("checksums 必须是非空对象")
        checksums = {}
    for name, digest in checksums.items():
        if not isinstance(name, str) or not isinstance(digest, str):
            errors.append("checksums 的键与值都必须是字符串")
            continue
        try:
            safe_arcname(name)
        except ValueError as exc:
            errors.append(f"checksums 路径非法: {exc}")
        if not _SHA256_RE.match(digest):
            errors.append(f"checksums[{name}] 不是 64 位小写 SHA-256")
        if isinstance(obj.get("commercialSafe"), bool) and obj["commercialSafe"] and is_nllb_path(name):
            errors.append(f"commercialSafe=true 的包出现 NLLB 文件: {name}")

    if isinstance(obj.get("commercialSafe"), bool) and obj["commercialSafe"]:
        for entry in entries:
            if isinstance(entry, dict) and isinstance(entry.get("id"), str):
                if "nllb" in entry["id"].lower():
                    errors.append("commercialSafe=true 的包出现 NLLB 模型条目")

    return errors


# ---------------------------------------------------------------------------
# 打包
# ---------------------------------------------------------------------------


@dataclass
class PackResult:
    pack: PackDef
    path: Path
    size_bytes: int
    file_count: int
    checksum_count: int


@dataclass
class SkipResult:
    pack: PackDef
    reason: str


def collect_pack_files(models_dir: Path, pack: PackDef) -> List[Tuple[Path, str]]:
    """返回 [(绝对路径, ZIP 内相对路径)]，已排序。"""
    items: List[Tuple[Path, str]] = []
    for mid in pack.model_ids:
        model = MODELS[mid]
        if model.id == "local-nllb" and pack.commercial_safe:
            raise ValueError("商用包内出现 NLLB，已中止")
        for root in _model_include_paths(models_dir, model):
            if not root.exists():
                continue
            if root.is_file():
                rel = root.relative_to(models_dir).as_posix()
                items.append((root, safe_arcname(rel)))
                continue
            for f in _iter_model_files(root):
                rel = f.relative_to(models_dir).as_posix()
                if pack.commercial_safe and is_nllb_path(rel):
                    continue
                items.append((f, safe_arcname(rel)))
    # 同一路径只保留一次
    dedup: Dict[str, Path] = {}
    for abs_path, rel in items:
        dedup.setdefault(rel, abs_path)
    return sorted(((p, name) for name, p in dedup.items()), key=lambda x: x[1])


def build_pack(
    models_dir: Path,
    pack: PackDef,
    dest: Path,
    created_at: str,
) -> PackResult:
    files = collect_pack_files(models_dir, pack)
    if not files:
        raise ValueError(f"{pack.filename} 没有可打包文件")

    entries = []
    for mid in pack.model_ids:
        model = MODELS[mid]
        entries.append(
            {
                "kind": model.kind,
                "id": model.id,
                "label": _model_label(model, models_dir),
                "rootDir": _entry_root_dir(model, models_dir),
                "unpackedMb": model.unpacked_mb,
                "ramMb": model.ram_mb,
                "license": model.license,
                "fileCount": _entry_file_count(models_dir, model),
            }
        )

    checksums: Dict[str, str] = {}
    total_files = len(files)

    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".part")
    if tmp.exists():
        tmp.unlink()

    try:
        with zipfile.ZipFile(
            tmp, "w", compression=zipfile.ZIP_STORED, allowZip64=True
        ) as zf:
            for abs_path, rel in files:
                if pack.commercial_safe and is_nllb_path(rel):
                    continue
                zf.write(abs_path, arcname=rel)
                suffix = PurePosixPath(rel).suffix.lower()
                if suffix in CHECKSUM_SUFFIXES:
                    checksums[rel] = sha256_file(abs_path)

            manifest = {
                "formatVersion": FORMAT_VERSION,
                "packId": pack.pack_id,
                "packName": pack.pack_name,
                "tier": pack.tier,
                "minRamGb": pack.min_ram_gb,
                "recommendedRamGb": pack.recommended_ram_gb,
                "commercialSafe": pack.commercial_safe,
                "createdAt": created_at,
                "description": pack.description,
                "entries": entries,
                "checksums": checksums,
            }
            errors = validate_manifest(manifest)
            if errors:
                raise ValueError("生成的 yubipack.json 不合规: " + "; ".join(errors))
            payload = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
            zf.writestr(MANIFEST_NAME, payload.encode("utf-8"))

        tmp.replace(dest)
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass

    return PackResult(
        pack=pack,
        path=dest,
        size_bytes=dest.stat().st_size,
        file_count=total_files,
        checksum_count=len(checksums),
    )


# ---------------------------------------------------------------------------
# 校验
# ---------------------------------------------------------------------------


def verify_pack(path: Path) -> Tuple[bool, List[str], Dict[str, object]]:
    """校验 .yubipack，返回 (是否通过, 错误列表, 摘要)。"""
    errors: List[str] = []
    summary: Dict[str, object] = {"path": str(path)}
    if not path.is_file():
        return False, [f"文件不存在: {path}"], summary

    try:
        with zipfile.ZipFile(path, "r") as zf:
            infos = zf.infolist()
            names = [i.filename for i in infos]
            summary["fileCount"] = len(infos)

            if len(names) != len(set(names)):
                errors.append("ZIP 内存在重复路径")

            for info in infos:
                try:
                    if safe_arcname(info.filename) != info.filename:
                        errors.append(f"路径未归一化: {info.filename}")
                except ValueError as exc:
                    errors.append(str(exc))
                if info.is_dir():
                    continue
                # Unix 符号链接（S_IFLNK = 0xA000）不允许
                mode = (info.external_attr >> 16) & 0xF000
                if mode == 0xA000:
                    errors.append(f"ZIP 内不允许符号链接: {info.filename}")

            if MANIFEST_NAME not in names:
                return False, errors + [f"缺少根目录清单 {MANIFEST_NAME}"], summary

            try:
                raw = zf.read(MANIFEST_NAME)
            except (zipfile.BadZipFile, OSError) as exc:
                return False, errors + [f"读取 {MANIFEST_NAME} 失败: {exc}"], summary
            if len(raw) > 8 * 1024 * 1024:
                return False, errors + ["yubipack.json 异常过大（>8MB）"], summary

            try:
                manifest = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                return False, errors + [f"yubipack.json 不是合法 UTF-8 JSON: {exc}"], summary

            errors.extend(validate_manifest(manifest))
            if not isinstance(manifest, dict):
                return False, errors, summary

            summary["packId"] = manifest.get("packId")
            summary["packName"] = manifest.get("packName")
            summary["tier"] = manifest.get("tier")
            summary["commercialSafe"] = manifest.get("commercialSafe")
            entry_count = len(manifest.get("entries") or [])
            summary["entryCount"] = entry_count

            checksums = manifest.get("checksums") or {}
            name_set = set(names)
            verified = 0
            for rel, expected in checksums.items():
                if rel not in name_set:
                    errors.append(f"清单中的文件不存在: {rel}")
                    continue
                try:
                    actual = hashlib.sha256(zf.read(rel)).hexdigest()
                except (zipfile.BadZipFile, OSError) as exc:
                    errors.append(f"读取 {rel} 失败（文件可能损坏）: {exc}")
                    continue
                if actual != expected:
                    errors.append(f"SHA-256 不匹配: {rel}（期望 {expected[:12]}…，实际 {actual[:12]}…）")
                else:
                    verified += 1
            summary["checksumsVerified"] = verified
            summary["checksumsTotal"] = len(checksums)

            # 每个 entry 的 rootDir 必须真实存在，fileCount 必须吻合
            for entry in manifest.get("entries") or []:
                if not isinstance(entry, dict):
                    continue
                root = entry.get("rootDir")
                if not isinstance(root, str):
                    continue
                prefix = root.rstrip("/") + "/"
                actual_count = sum(
                    1
                    for n in names
                    if n == root or n.startswith(prefix)
                )
                declared = entry.get("fileCount")
                if actual_count == 0:
                    errors.append(f"entry {entry.get('id')} 的 rootDir 不存在: {root}")
                elif isinstance(declared, int) and declared != actual_count:
                    errors.append(
                        f"entry {entry.get('id')} fileCount 不一致: 声明 {declared}，实际 {actual_count}"
                    )

            if manifest.get("commercialSafe") is True:
                for n in names:
                    if is_nllb_path(n):
                        errors.append(f"商用包（commercialSafe=true）内出现 NLLB: {n}")

    except zipfile.BadZipFile as exc:
        return False, errors + [f"不是合法 ZIP / 文件已损坏: {exc}"], summary
    except OSError as exc:
        return False, errors + [f"读取失败: {exc}"], summary

    return (not errors), errors, summary


# ---------------------------------------------------------------------------
# 演示 fixture
# ---------------------------------------------------------------------------

DEMO_FILES: Dict[str, Tuple[str, ...]] = {
    "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8": (
        "encoder.int8.onnx",
        "decoder.int8.onnx",
        "tokens.txt",
    ),
    "sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20": (
        "encoder-epoch-99-avg-1.int8.onnx",
        "decoder-epoch-99-avg-1.int8.onnx",
        "joiner-epoch-99-avg-1.int8.onnx",
        "tokens.txt",
    ),
    "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25": (
        "conv_frontend.onnx",
        "encoder.int8.onnx",
        "decoder.int8.onnx",
        "tokenizer/tokenizer.json",
    ),
    "sherpa-onnx-whisper-turbo": (
        "turbo-encoder.int8.onnx",
        "turbo-decoder.int8.onnx",
        "turbo-tokens.txt",
    ),
    "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01": (
        "encoder.int8.onnx",
        "encoder.int8.onnx.data",
        "decoder.int8.onnx",
        "tokens.txt",
    ),
    "onnx/opus-fr-en": (
        "encoder.int8.onnx",
        "decoder_init.int8.onnx",
        "decoder_past.int8.onnx",
        "spm_source.bin",
        "spm_target.bin",
        "mt_meta.json",
    ),
    "onnx/opus-en-zh": (
        "encoder.int8.onnx",
        "decoder_init.int8.onnx",
        "decoder_past.int8.onnx",
        "spm_source.bin",
        "spm_target.bin",
        "mt_meta.json",
    ),
}


DEMO_MARKER = ".yubi-demo-fixtures"


def create_demo_fixtures(dest: Path, with_nllb: bool = False) -> Path:
    """生成结构完整、文件名与 ModelSpecs.kt / OrtMt.kt 对齐的微型占位模型。

    安全护栏：只覆盖「空目录」或上一次由本函数生成的目录（带 marker），
    避免误把真实模型目录当成 fixture 清空。
    """
    if dest.exists():
        entries = list(dest.iterdir())
        if entries and not (dest / DEMO_MARKER).is_file():
            raise ValueError(
                f"拒绝覆盖非演示目录：{dest}（缺少 {DEMO_MARKER} 标记）。"
                "请换一个空目录，避免误删真实模型。"
            )
        shutil.rmtree(dest)
    dest.mkdir(parents=True, exist_ok=True)
    (dest / DEMO_MARKER).write_text(
        "由 build_cn_release_pack.py --demo-fixtures 生成的占位目录，可安全删除。\n",
        encoding="utf-8",
    )

    def write_placeholder(path: Path, size: int = 512) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        payload = ("YUBI-DEMO " + path.name + " ").encode("utf-8")
        pad = max(0, size - len(payload))
        path.write_bytes(payload + b"\x00" * pad)

    for rel_dir, filenames in DEMO_FILES.items():
        for name in filenames:
            write_placeholder(dest / rel_dir / name)

    # 额外放一个非关键文件，验证它不会被写进 checksums 但仍会随包释放
    (dest / "sherpa-onnx-whisper-turbo" / "README-DEMO.txt").write_text(
        "演示占位文件，不是真实权重。\n", encoding="utf-8"
    )

    if with_nllb:
        nllb = dest / "onnx/nllb-600m"
        for name in (
            "encoder.int8.onnx",
            "decoder_init.int8.onnx",
            "decoder_past.int8.onnx",
            "nllb_vocab.txt",
            "nllb_merges.txt",
            "nllb_meta.txt",
        ):
            write_placeholder(nllb / name)
    return dest


# ---------------------------------------------------------------------------
# 交付目录文案
# ---------------------------------------------------------------------------

THIRD_PARTY_LICENSES = """Plume-语笔 第三方组件与模型许可声明
========================================
本文件随 Plume-语笔（语笔）国内发行包一同提供。安装、复制或再分发本软件及其离线模型包，
即表示您已阅读并同意下列各组件的许可条款。

一、运行时与基础库
------------------
1. sherpa-onnx 2.0.3
   许可：Apache-2.0
   版权：k2-fsa / sherpa-onnx 贡献者
   说明：随 APK 分发（含 libonnxruntime.so），未修改。

2. ONNX Runtime 1.32
   许可：MIT
   版权：Microsoft Corporation 及 ONNX Runtime 贡献者
   说明：以 Java 绑定 + 原生库形式随 APK 分发；原生库 SONAME 经过改名以便共存，属再分发修改。

3. Silero VAD
   许可：MIT
   版权：Silero Team
   说明：silero_vad.onnx 随 APK 分发。

4. Apache Commons Compress 1.21
   许可：Apache-2.0
   版权：Apache Software Foundation
   说明：仅用于解压 .tar.bz2 兼容包。

二、语音识别模型（随对应 .yubipack 分发）
----------------------------------------
5. NVIDIA Canary 180M Flash
   许可：Creative Commons Attribution 4.0 International（CC BY 4.0）
   署名：NVIDIA（Canary 180M Flash）
   修改说明：本项目使用 INT8 量化后的 ONNX 形式，属对原权重的修改。
   许可全文：https://creativecommons.org/licenses/by/4.0/legalcode
   说明：CC BY 4.0 允许商用；不含专利与商标授权，不得以 NVIDIA 名义背书。

6. Whisper Large-v3-Turbo
   许可：MIT（父模型 Whisper large-v3 为 Apache-2.0）
   版权：OpenAI
   修改说明：使用社区导出的 INT8 ONNX 形式，属对原权重的修改。

7. Qwen3-ASR 0.6B
   许可：Apache-2.0
   版权：Alibaba Cloud Qwen Team
   修改说明：使用 INT8 量化 ONNX 形式，属对原权重的修改。

8. Cohere Transcribe 2B
   许可：Apache-2.0
   版权：Cohere Labs
   修改说明：使用 INT8 量化 ONNX 形式，属对原权重的修改。
   提示：上游权重为 gated 发布，商业分发前请再次核对当时生效的模型条款。

9. Zipformer Bilingual Streaming（中英）
   许可：Apache-2.0
   版权：k2-fsa / sherpa-onnx 贡献者
   说明：sherpa-onnx 官方发布的中英双语流式示例模型。

三、端侧翻译模型（随对应 .yubipack 分发）
----------------------------------------
10. OPUS-MT（Helsinki-NLP opus-mt-fr-en 与 opus-mt-en-zh）
    许可：Creative Commons Attribution 4.0 International（CC BY 4.0）
    署名：Helsinki-NLP / OPUS-MT
    修改说明：本项目导出为 ONNX INT8 两段级联（fr→en→zh），属对原权重的修改。
    许可全文：https://creativecommons.org/licenses/by/4.0/legalcode

四、明确不随商用包分发的模型
----------------------------
NLLB-200 distilled 600M
    许可：CC BY-NC 4.0（非商用）
    版权：Meta AI
    说明：本项目商用发行包、网盘交付目录与官方下载源均不包含该权重。
    仅当用户显式使用 --allow-non-commercial-nllb 生成的“仅个人测试”包才会出现，
    且该包 commercialSafe=false，禁止用于任何商业销售、预装或对外服务。

五、Apache-2.0 与 MIT 许可要点
-----------------------------
- Apache-2.0：允许商用、修改、再分发；须保留版权、许可与 NOTICE，并标注修改。
  全文：https://www.apache.org/licenses/LICENSE-2.0
- MIT：允许商用、修改、再分发；须保留版权与许可声明。
- CC BY 4.0：允许商用、修改、再分发；须给出适当署名、许可链接并标明是否修改。

六、免责声明
------------
本软件按“现状”提供，不附带任何明示或默示担保。语音识别与翻译结果受口音、噪声、
设备性能与模型能力影响，可能存在错误，请勿用于医疗、法律、金融等高风险决策场景。
"""


def write_third_party_licenses(path: Path) -> None:
    path.write_text(THIRD_PARTY_LICENSES, encoding="utf-8")


def write_network_readme(
    path: Path,
    version: str,
    results: Sequence[PackResult],
    apk_name: Optional[str],
    apk_size: Optional[int],
) -> None:
    lines: List[str] = []
    lines.append("Plume-语笔 国内发行包 · 网盘目录说明")
    lines.append("=" * 40)
    lines.append(f"版本：v{version}")
    lines.append("")
    lines.append("【第一次用，按这个顺序看】")
    lines.append("  1. 先点开根目录的《【先看我】手机安装与使用图文说明书.html》")
    lines.append("  2. 安装 1_安装包 里的 APK")
    lines.append("  3. 打开语笔，按首屏“本机性能体检”推荐，只下载 2_离线模型包 里对应的那 1 个包")
    lines.append("  4. 下载完不要解压，直接在网盘/文件管理里点开 .yubipack，选择“用语笔打开”")
    lines.append("")
    lines.append("【文件清单】")
    lines.append("")
    lines.append("  【先看我】手机安装与使用图文说明书.html")
    lines.append("      图文教程，手机浏览器/微信/夸克打开即可，不需要联网。")
    lines.append("")
    if apk_name:
        size_text = human_size(apk_size or 0)
        lines.append(f"  1_安装包/{apk_name}  （{size_text}）")
        lines.append("      语笔主程序，安卓 8.0 及以上、64 位手机专用。")
        lines.append(f"  1_安装包/{apk_name}.sha256")
        lines.append("      安装包校验值，用于确认下载完整（普通用户可忽略）。")
    else:
        lines.append("  1_安装包/（本次构建未提供 APK，请把正式 APK 放进这个目录）")
    lines.append("")
    lines.append("  2_离线模型包/  里的 .yubipack 是离线模型包：")
    for res in results:
        p = res.pack
        lines.append(f"    - {p.filename}")
        lines.append(
            f"        {p.pack_name} ｜ 解压后约 {sum(MODELS[m].unpacked_mb for m in p.model_ids)} MB"
            f" ｜ 建议 {p.min_ram_gb}GB 内存以上 ｜ {human_size(res.size_bytes)}"
        )
        lines.append(f"        适合：{'、'.join(MODELS[m].label for m in p.model_ids)}")
    lines.append("")
    lines.append("  THIRD_PARTY_LICENSES.txt")
    lines.append("      开源组件与模型许可署名，商用合规凭证，请勿删除。")
    lines.append("  SHA256SUMS.txt")
    lines.append("      全部文件的 SHA-256 校验清单。")
    lines.append("")
    lines.append("【重要提醒】")
    lines.append("  · .yubipack 千万不要手动解压，也不要把后缀改成 .zip；直接点开选“用语笔打开”。")
    lines.append("  · 一部手机只装一个档位包即可；装多个包会重复占用存储。")
    lines.append("  · 仅支持安卓 64 位手机（arm64-v8a），不支持苹果手机与 32 位老机型。")
    lines.append("  · 所有识别与翻译都在手机本地完成，安装导入后断网也能用。")
    lines.append("")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def write_sha256sums(root: Path, path: Path) -> None:
    lines: List[str] = []
    for f in sorted(root.rglob("*")):
        if not f.is_file() or f == path:
            continue
        rel = f.relative_to(root).as_posix()
        lines.append(f"{sha256_file(f)}  {rel}")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------
# APK 处理
# ---------------------------------------------------------------------------


def apk_looks_debug(path: Path) -> bool:
    if "debug" in path.name.lower():
        return True
    try:
        with zipfile.ZipFile(path, "r") as zf:
            for info in zf.infolist():
                if info.filename.upper().startswith("META-INF/") and info.filename.upper().endswith(
                    (".RSA", ".DSA", ".EC")
                ):
                    blob = zf.read(info.filename)
                    if any(marker in blob for marker in APK_DEBUG_MARKERS):
                        return True
    except (zipfile.BadZipFile, OSError):
        return False
    return False


def copy_apk(apk: Path, dest_dir: Path) -> Tuple[Path, str, bool]:
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest = dest_dir / apk.name
    shutil.copy2(apk, dest)
    digest = sha256_file(dest)
    (dest_dir / (apk.name + ".sha256")).write_text(
        f"{digest}  {apk.name}\n", encoding="utf-8"
    )
    return dest, digest, apk_looks_debug(dest)


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------


def read_app_version(repo_root: Path) -> str:
    gradle = repo_root / "android-app/app/build.gradle.kts"
    if not gradle.is_file():
        gradle = repo_root / "android-app/app/build.gradle"
    if gradle.is_file():
        text = gradle.read_text(encoding="utf-8", errors="replace")
        m = re.search(r'versionName\s*=?\s*"([^"]+)"', text)
        if m:
            return m.group(1)
    return "1.0.0"


def _print_pack_table(results: Sequence[PackResult]) -> None:
    if not results:
        print("  （本次没有生成任何模型包）")
        return
    width = max(len(r.path.name) for r in results)
    for r in results:
        ram = sum(MODELS[m].ram_mb for m in r.pack.model_ids)
        print(
            f"  ✅ {r.path.name.ljust(width)}  {human_size(r.size_bytes):>10}"
            f"  {r.file_count:>3} 文件  {len(r.pack.model_ids)} 模型  峰值内存约 {ram / 1000:.1f} GB"
        )


def run_build(args: argparse.Namespace) -> int:
    repo_root = Path(__file__).resolve().parent.parent
    version = args.version or read_app_version(repo_root)
    created_at = args.created_at or date.today().isoformat()

    if args.out_dir:
        out_dir = Path(args.out_dir).expanduser().resolve()
    else:
        out_dir = (repo_root / "dist" / f"cn-release-v{version}").resolve()

    # ---- 准备模型源目录 ----
    temp_fixtures: Optional[tempfile.TemporaryDirectory] = None
    models_dir: Optional[Path] = None
    if args.demo_fixtures:
        if args.fixtures_out:
            try:
                models_dir = create_demo_fixtures(
                    Path(args.fixtures_out).expanduser().resolve()
                )
            except ValueError as exc:
                print(f"错误：{exc}", file=sys.stderr)
                return 2
            print(f"[演示] 已生成占位模型目录（保留）：{models_dir}")
        else:
            temp_fixtures = tempfile.TemporaryDirectory(prefix="yubi-demo-models-")
            models_dir = create_demo_fixtures(Path(temp_fixtures.name) / "models")
            print(f"[演示] 已在临时目录生成占位模型：{models_dir}")
        print("[演示] 注意：占位文件只有几百字节，仅用于联调导入流程，不能用于真实识别。")
    elif args.models_dir:
        models_dir = Path(args.models_dir).expanduser().resolve()
    else:
        print("错误：请用 --models-dir 指定模型源目录，或使用 --demo-fixtures。", file=sys.stderr)
        return 2

    if not models_dir.is_dir():
        print(f"错误：模型源目录不存在：{models_dir}", file=sys.stderr)
        return 2

    # ---- NLLB 合规检查（目录名可能带 -fp32 等后缀，一并识别） ----
    nllb_candidates: List[Path] = []
    onnx_root = models_dir / "onnx"
    if onnx_root.is_dir():
        nllb_candidates.extend(
            p for p in onnx_root.iterdir() if p.is_dir() and "nllb" in p.name.lower()
        )
    nllb_candidates.extend(
        p for p in models_dir.iterdir() if p.is_dir() and "nllb" in p.name.lower()
    )
    nllb_present = bool(nllb_candidates)
    shown = "、".join(
        sorted({p.relative_to(models_dir).as_posix() for p in nllb_candidates})
    )
    if nllb_present and not args.allow_non_commercial_nllb:
        print("")
        print(f"🚫 合规拦截：检测到 NLLB 目录：{shown or 'onnx/nllb-600m'}")
        print("   NLLB-200 使用 CC BY-NC 4.0（非商用）许可，不允许进入任何商用发行包。")
        print("   本次构建会自动忽略该目录，不会打进任何 .yubipack。")
        print("   如仅用于个人测试，可显式加 --allow-non-commercial-nllb（会单独生成 commercialSafe=false 的包）。")
        print("")

    # ---- 选择套餐 ----
    selected: List[PackDef] = list(PACKS)
    if args.packs:
        wanted = [x.strip() for x in args.packs.split(",") if x.strip()]
        unknown = [x for x in wanted if x not in PACK_BY_KEY]
        if unknown:
            print(f"错误：未知套餐键 {unknown}；可选：{', '.join(PACK_BY_KEY)}", file=sys.stderr)
            return 2
        selected = [PACK_BY_KEY[x] for x in wanted]

    available: List[Tuple[PackDef, Path]] = []
    skipped: List[SkipResult] = []
    for pack in selected:
        missing_models: List[str] = []
        for mid in pack.model_ids:
            ok, _, missing = _model_is_complete(models_dir, MODELS[mid])
            if not ok:
                detail = "、".join(missing)
                missing_models.append(f"{mid}（缺少 {detail}）")
        if missing_models:
            skipped.append(SkipResult(pack, "；".join(missing_models)))
        else:
            available.append((pack, models_dir))

    if args.strict and skipped:
        print("❌ --strict 模式：以下套餐因模型不完整而无法打包：", file=sys.stderr)
        for sk in skipped:
            print(f"   - {sk.pack.filename}: {sk.reason}", file=sys.stderr)
        return 1

    if skipped:
        print("⚠️  以下套餐已跳过（模型源目录不完整）：")
        for sk in skipped:
            print(f"   - {sk.pack.filename}")
            print(f"     缺少：{sk.reason}")
        print("")

    if args.allow_non_commercial_nllb:
        if nllb_present:
            ok, _, missing = _model_is_complete(models_dir, MODELS["local-nllb"])
            if ok:
                available.append((NLLB_PACK, models_dir))
                print("⚠️  已按 --allow-non-commercial-nllb 追加个人测试包（commercialSafe=false，禁止商用）。")
            else:
                print(f"⚠️  NLLB 目录不完整，个人测试包跳过：{'、'.join(missing)}")
        else:
            print("⚠️  指定了 --allow-non-commercial-nllb，但未找到 onnx/nllb-600m，跳过个人测试包。")

    if not available:
        print("错误：没有任何可打包的套餐。请检查 --models-dir 目录结构。", file=sys.stderr)
        return 1

    # ---- 组装输出目录 ----
    pack_dir = out_dir / "2_离线模型包"
    apk_dir = out_dir / "1_安装包"
    out_dir.mkdir(parents=True, exist_ok=True)
    pack_dir.mkdir(parents=True, exist_ok=True)
    apk_dir.mkdir(parents=True, exist_ok=True)

    # 清理上次构建残留的模型包，避免新旧版本混在一起
    for old in pack_dir.glob("*.yubipack"):
        old.unlink()
    for old in pack_dir.glob("*.part"):
        old.unlink()

    print(f"[输出] {out_dir}")
    print(f"[版本] v{version} ｜ 构建日期 {created_at}")
    print("")

    results: List[PackResult] = []
    for pack, src in available:
        dest = pack_dir / pack.filename
        try:
            res = build_pack(src, pack, dest, created_at)
        except (ValueError, OSError) as exc:
            print(f"❌ {pack.filename} 打包失败：{exc}", file=sys.stderr)
            return 1
        results.append(res)
        print(f"  → 已生成 {pack.filename}（{human_size(res.size_bytes)}，{res.file_count} 个文件）")

    print("")
    print("模型包汇总：")
    _print_pack_table(results)

    # ---- APK ----
    print("")
    apk_name: Optional[str] = None
    apk_size: Optional[int] = None
    if args.apk:
        apk_path = Path(args.apk).expanduser().resolve()
        if not apk_path.is_file():
            print(f"错误：APK 不存在：{apk_path}", file=sys.stderr)
            return 1
        dest, digest, debug = copy_apk(apk_path, apk_dir)
        apk_name = dest.name
        apk_size = dest.stat().st_size
        print(f"  → APK 已复制：1_安装包/{dest.name}（{human_size(apk_size)}）")
        print(f"     SHA-256 {digest}")
        if debug:
            print("")
            print("  " + "=" * 68)
            print("  ⚠️  警告：检测到 debug 签名 / debug 文件名！")
            print("  ⚠️  这个 APK 不适合直接卖给买家：请先用正式签名打包再重跑本脚本。")
            print("  " + "=" * 68)
            print("")
    else:
        print("  （未提供 --apk，1_安装包 目录留空；发布前请放入正式签名的 APK）")

    # ---- 说明书 ----
    guide_src = (
        Path(args.guide).expanduser().resolve()
        if args.guide
        else repo_root / "docs/cn-release/install_guide_mobile.html"
    )
    guide_dest = out_dir / "【先看我】手机安装与使用图文说明书.html"
    if guide_src.is_file():
        shutil.copy2(guide_src, guide_dest)
        print(f"  → 说明书已复制：{guide_dest.name}")
    else:
        print(f"  ⚠️  未找到手机说明书：{guide_src}（请先创建 docs/cn-release/install_guide_mobile.html）")

    # ---- 许可与目录说明 ----
    write_third_party_licenses(out_dir / "THIRD_PARTY_LICENSES.txt")
    write_network_readme(
        out_dir / "网盘目录说明.txt", version, results, apk_name, apk_size
    )
    write_sha256sums(out_dir, out_dir / "SHA256SUMS.txt")
    print("  → 已生成 THIRD_PARTY_LICENSES.txt / 网盘目录说明.txt / SHA256SUMS.txt")

    # ---- 自检：重新校验每个包 ----
    print("")
    print("自检（--verify 逻辑）：")
    all_ok = True
    for res in results:
        ok, errors, summary = verify_pack(res.path)
        if ok:
            print(
                f"  ✅ {res.path.name}  SHA-256 {summary.get('checksumsVerified')}/"
                f"{summary.get('checksumsTotal')} 全部匹配"
            )
        else:
            all_ok = False
            print(f"  ❌ {res.path.name}", file=sys.stderr)
            for err in errors:
                print(f"     - {err}", file=sys.stderr)

    if temp_fixtures is not None:
        temp_fixtures.cleanup()

    print("")
    if all_ok:
        print(f"完成。整套网盘交付目录已就绪：{out_dir}")
        return 0
    print("构建完成，但自检未通过，请检查上面的错误。", file=sys.stderr)
    return 1


def run_verify(path: Path) -> int:
    ok, errors, summary = verify_pack(path)
    print(f"校验：{path}")
    if isinstance(summary.get("packName"), str):
        print(f"  包名：{summary.get('packName')}")
        print(f"  packId：{summary.get('packId')} ｜ tier：{summary.get('tier')}")
        print(f"  商用安全：{'是' if summary.get('commercialSafe') else '否（仅个人测试）'}")
        print(
            f"  文件：{summary.get('fileCount')} 个 ｜ 模型条目：{summary.get('entryCount')} 个"
        )
        print(
            f"  SHA-256：{summary.get('checksumsVerified')}/{summary.get('checksumsTotal')} 匹配"
        )
    if ok:
        print("✅ 通过：结构、路径、文件与 SHA-256 全部正常。")
        return 0
    print("❌ 未通过：")
    for err in errors:
        print(f"   - {err}")
    return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="build_cn_release_pack.py",
        description="构建 Plume-语笔 国内发行 .yubipack 离线模型包与网盘交付目录。",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例：\n"
            "  python3 scripts/build_cn_release_pack.py --models-dir ./models --apk 语笔.apk\n"
            "  python3 scripts/build_cn_release_pack.py --demo-fixtures --out-dir /tmp/yubi-demo\n"
            "  python3 scripts/build_cn_release_pack.py --verify 单包_Canary轻量法欧语.yubipack\n"
        ),
    )
    parser.add_argument("--models-dir", help="模型源目录（含 ASR 模型目录与 onnx/）")
    parser.add_argument(
        "--out-dir",
        help="交付目录（默认 dist/cn-release-v<版本>/）",
    )
    parser.add_argument("--version", help="版本号（默认读取 android-app 的 versionName）")
    parser.add_argument("--apk", help="正式签名的 APK 路径（复制进 1_安装包/ 并生成 .sha256）")
    parser.add_argument("--guide", help="手机说明书 HTML 路径（默认 docs/cn-release/install_guide_mobile.html）")
    parser.add_argument(
        "--created-at",
        help="写入 yubipack.json 的创建日期 YYYY-MM-DD（默认今天）",
    )
    parser.add_argument(
        "--packs",
        help="只构建指定套餐，逗号分隔：" + ",".join(PACK_BY_KEY),
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="任一选中套餐缺少模型文件时直接失败（默认跳过并汇报）",
    )
    parser.add_argument(
        "--demo-fixtures",
        action="store_true",
        help="生成微型占位模型并跑完整打包流程（CI / Android 联调用）",
    )
    parser.add_argument(
        "--fixtures-out",
        help="配合 --demo-fixtures：把占位模型写到指定目录并保留（默认用临时目录）",
    )
    parser.add_argument(
        "--allow-non-commercial-nllb",
        action="store_true",
        help="仅供个人测试：额外生成 commercialSafe=false 的 NLLB 单包（严禁商用）",
    )
    parser.add_argument(
        "--verify",
        metavar="PACK",
        help="校验指定 .yubipack 的结构、路径、文件与 SHA-256",
    )
    return parser


def _configure_stdio() -> None:
    """Windows 控制台/重定向到文件时统一用 UTF-8，避免中文与符号乱码。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        except (AttributeError, OSError, ValueError):
            pass


def main(argv: Optional[Sequence[str]] = None) -> int:
    _configure_stdio()
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.verify:
        return run_verify(Path(args.verify).expanduser().resolve())

    if not args.demo_fixtures and not args.models_dir:
        parser.error("必须提供 --models-dir，或使用 --demo-fixtures")

    return run_build(args)


if __name__ == "__main__":
    sys.exit(main())

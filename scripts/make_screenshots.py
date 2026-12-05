"""把真机截图裁剪成适合放进 README 的尺寸。

真机截图（1216x2640）顶部是系统状态栏 + 应用栏（页面标题 + 副标题），
其中副标题带设备型号，不适合作为开源仓库的展示图；这里统一裁掉顶部，
只保留内容区，再缩到 560 px 宽，便于 GitHub 快速加载。

用法：
    python scripts/make_screenshots.py

输入：logs/adbtmp/*.png（真机 adb exec-out screencap 的原始截图）
输出：docs/screenshots/*.png
"""

from __future__ import annotations

import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "logs" / "adbtmp"
DST = ROOT / "docs" / "screenshots"

# 源文件名 -> 目标文件名；crop_top=False 表示原样保留（对话框自带标题，不含设备信息）
JOBS = [
    ("v160_home.png", "01-transcribe.png", True),
    ("v160_dialog.png", "02-model-manager.png", False),
    ("v160_translate.png", "03-translate.png", True),
    ("p4_params.png", "04-params.png", True),
]

CROP_TOP = 400   # 去掉状态栏 + 应用栏（页面标题、副标题）
TARGET_W = 560   # 输出宽度（保持比例）
QUALITY_LEVELS = 16


def main() -> int:
    DST.mkdir(parents=True, exist_ok=True)
    for src_name, dst_name, crop in JOBS:
        src = SRC / src_name
        if not src.exists():
            print(f"skip (missing): {src_name}")
            continue
        im = Image.open(src).convert("RGB")
        if crop:
            w, h = im.size
            im = im.crop((0, min(CROP_TOP, h - 1), w, h))
        w, h = im.size
        im = im.resize((TARGET_W, round(h * TARGET_W / w)), Image.LANCZOS)
        out = DST / dst_name
        im.save(out, optimize=True, compress_level=9)
        print(f"{src_name} -> {dst_name}  {im.size[0]}x{im.size[1]}  {out.stat().st_size // 1024} KB")
    return 0


if __name__ == "__main__":
    sys.exit(main())

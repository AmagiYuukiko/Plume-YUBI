"""把 ONNX Runtime 的 libonnxruntime.so 改名成 libonnxrt_arm1.so，让它能和
sherpa-onnx 自带的那份 libonnxruntime.so 同时装进一个 APK。

背景
----
sherpa-onnx-2.0.3.aar 和 onnxruntime-android-1.28.0.aar 各带一个
`lib/arm64-v8a/libonnxruntime.so`，AGP 合并 native libs 时直接报
`DuplicateRelativeFileException`。用 pickFirsts 只留一份行不通：
sherpa AAR 里那份是 strip 过的，没有导出 `OrtGetApiBase`，JT 的 JNI 桥
`libonnxruntime4j_jni.so` 加载时报
`cannot locate symbol "OrtGetApiBase"`；换成 ORT 官方那份，sherpa 的
`libsherpa-onnx-jni.so` 又因为符号集不同而加载失败。

做法
----
1. ORT 官方 `libonnxruntime.so` → 改名为 `libonnxrt_arm1.so`
   （同时改 DT_SONAME，否则 linker 会把 sherpa 已加载的同名库当成
   依赖满足，又指回旧的那份）。
2. `libonnxruntime4j_jni.so` 的 DT_NEEDED 从 `libonnxruntime.so`
   改成 `libonnxrt_arm1.so`。

`libonnxruntime.so` 与 `libonnxrt_arm1.so` 都是 18 个字符，所以可以直接
在字符串表里等长替换，不用改 ELF 结构、不用 patchelf。

用法
----
    python scripts/patch_ort_so.py \
        --ort  logs/adbtmp/ort/jni/arm64-v8a/libonnxruntime.so \
        --jni  logs/adbtmp/ort/jni/arm64-v8a/libonnxruntime4j_jni.so \
        --out  android-app/app/src/main/jniLibs/arm64-v8a
"""

from __future__ import annotations

import argparse
import pathlib
import shutil
import sys

OLD = b"libonnxruntime.so"
NEW = b"libonnxrt_arm2.so"


def patch(src: pathlib.Path, dst: pathlib.Path, expect: str) -> int:
    if len(OLD) != len(NEW):  # pragma: no cover - 常量自检
        raise SystemExit(f"名字长度不同：{len(OLD)} vs {len(NEW)}，无法等长替换")

    data = src.read_bytes()
    hits = data.count(OLD)
    if hits == 0:
        raise SystemExit(f"{src} 里找不到 {OLD.decode()}，不是预期的文件？")

    out = data.replace(OLD, NEW)
    if len(out) != len(data):  # pragma: no cover - replace 等长必然成立
        raise SystemExit("替换后长度变了，说明出现了意外的非等长匹配")
    if out.count(NEW) != hits:  # pragma: no cover
        raise SystemExit("替换计数不一致")

    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(out)
    print(f"{src.name:28} -> {dst.name:24} {hits} hit(s)  {expect}")
    return hits


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--ort", required=True, help="ORT 官方 libonnxruntime.so")
    ap.add_argument("--jni", required=True, help="libonnxruntime4j_jni.so")
    ap.add_argument("--out", required=True, help="jniLibs/<abi> 输出目录")
    ap.add_argument("--abi-check", default="arm64-v8a")
    args = ap.parse_args(argv)

    ort = pathlib.Path(args.ort)
    jni = pathlib.Path(args.jni)
    out = pathlib.Path(args.out)
    for p in (ort, jni):
        if not p.is_file():
            raise SystemExit(f"找不到文件：{p}")

    # 1) ORT 运行库改名（DT_SONAME 一起改）
    patch(ort, out / NEW.decode(), "libonnxruntime.so + DT_SONAME")
    # 2) JNI 桥的 DT_NEEDED 指向新名字
    patch(jni, out / "libonnxruntime4j_jni.so", "DT_NEEDED")

    # 3) 顺手清掉旧的同名库，避免 AGP 再撞车
    stale = out / "libonnxruntime.so"
    if stale.exists():
        shutil.move(str(stale), str(stale.with_suffix(".so.bak")))
        print(f"移走冲突的旧库：{stale.name} -> {stale.name}.bak")

    print("\n输出目录：")
    for f in sorted(out.glob("*.so")):
        print(f"  {f.name:28} {f.stat().st_size:>12,} B")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

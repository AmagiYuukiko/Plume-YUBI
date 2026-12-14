"""精确对齐 ORT 1.28.0 JNI 桥的 ELF64 符号版本（VERS_1.28.0 -> VERS_1.28.2），
使 ai.onnxruntime 的 Java/JNI 桥直接复用 sherpa-onnx-2.0.3.aar 内置的单份 libonnxruntime.so。

背景与安全性
------------
- sherpa-onnx-2.0.3.aar 自带 libonnxruntime.so（ORT 1.28.2，导出 OrtGetApiBase /
  OrtSessionOptionsAppendExecutionProvider_CPU / _Nnapi，符号版本 VERS_1.28.2）；
- Maven 官方 com.microsoft.onnxruntime:onnxruntime-android:1.28.0 同属 ORT 1.28
  （ORT_API_VERSION = 28，C-API vtable 完全一致），其 libonnxruntime4j_jni.so
  仅因补丁号差异在 .gnu.version_r (SHT_GNU_verneed) 中声明了 VERS_1.28.0；
- 本脚本严格解析 ELF64 节头定位 SHT_GNU_verneed 与关联的 .dynstr，仅改写匹配的
  Elf64_Vernaux 条目（vna_name 字符串等长替换 + 重算 SysV elf_hash），绝不盲改二进制。
"""

from __future__ import annotations

import argparse
import pathlib
import struct
import sys

SHT_GNU_VERNEED = 0x6FFFFFFE


def elf_hash(name: bytes) -> int:
    h = 0
    for b in name:
        h = (h << 4) + b
        g = h & 0xF0000000
        if g:
            h ^= g >> 24
        h &= ~g
    return h & 0xFFFFFFFF


def align_verneed(data: bytes, old_ver: bytes = b"VERS_1.28.0", new_ver: bytes = b"VERS_1.28.2") -> tuple[bytes, int]:
    if len(old_ver) != len(new_ver):
        raise ValueError(f"版本名必须等长：{old_ver!r} vs {new_ver!r}")
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise ValueError("不是有效的 64 位小端 ELF 文件")

    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize, e_shnum = struct.unpack_from("<HH", data, 58)
    if e_shoff == 0 or e_shnum == 0 or e_shoff + e_shentsize * e_shnum > len(data):
        raise ValueError("ELF 节头表越界")

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, _flags, _addr, sh_offset, sh_size, sh_link = struct.unpack_from("<IIQQQQI", data, off)
        sections.append((sh_type, sh_offset, sh_size, sh_link))

    buf = bytearray(data)
    old_hash = elf_hash(old_ver)
    new_hash = elf_hash(new_ver)
    patched = 0

    for sh_type, sh_offset, sh_size, sh_link in sections:
        if sh_type != SHT_GNU_VERNEED:
            continue
        if sh_link >= len(sections):
            raise ValueError("SHT_GNU_verneed 关联的 strtab 索引非法")
        _, str_off, str_size, _ = sections[sh_link]

        cur = sh_offset
        end = sh_offset + sh_size
        while cur < end:
            vn_version, vn_cnt, _vn_file, vn_aux, vn_next = struct.unpack_from("<HHIII", buf, cur)
            if vn_version != 1:
                raise ValueError(f"不支持的 Verneed 版本：{vn_version}")
            aux_cur = cur + vn_aux
            for _ in range(vn_cnt):
                vna_hash, _vna_flags, _vna_other, vna_name, vna_next = struct.unpack_from("<IHHII", buf, aux_cur)
                name_start = str_off + vna_name
                name_end = buf.find(b"\x00", name_start, str_off + str_size)
                if name_end < 0:
                    raise ValueError("版本字符串未以 NUL 结尾")
                name_bytes = bytes(buf[name_start:name_end])
                if name_bytes == old_ver:
                    if vna_hash != old_hash:
                        raise ValueError(f"Vernaux hash 异常：期望 {old_hash:#x}，实际 {vna_hash:#x}")
                    buf[name_start:name_end] = new_ver
                    struct.pack_into("<I", buf, aux_cur, new_hash)
                    patched += 1
                if vna_next == 0:
                    break
                aux_cur += vna_next
            if vn_next == 0:
                break
            cur += vn_next

    return bytes(buf), patched


def run_self_test() -> int:
    # 构造最小含 .dynstr + SHT_GNU_verneed 的合成 ELF64
    dynstr = b"\x00libonnxruntime.so\x00VERS_1.28.0\x00"
    file_off = 1
    ver_off = dynstr.index(b"VERS_1.28.0")
    verneed = struct.pack("<HHIII", 1, 1, file_off, 16, 0) + struct.pack(
        "<IHHII", elf_hash(b"VERS_1.28.0"), 0, 2, ver_off, 0
    )
    # Header (64) + dynstr + verneed + 3 section headers (null, dynstr, verneed)
    dynstr_off = 64
    verneed_off = dynstr_off + len(dynstr)
    shoff = verneed_off + len(verneed)
    ehdr = bytearray(64)
    ehdr[0:4] = b"\x7fELF"
    ehdr[4] = 2
    ehdr[5] = 1
    ehdr[6] = 1
    struct.pack_into("<Q", ehdr, 40, shoff)
    struct.pack_into("<HH", ehdr, 58, 64, 3)

    sh_null = bytes(64)
    sh_str = struct.pack("<IIQQQQIIQQ", 0, 3, 0, 0, dynstr_off, len(dynstr), 0, 0, 1, 0)
    sh_vn = struct.pack("<IIQQQQIIQQ", 0, SHT_GNU_VERNEED, 0, 0, verneed_off, len(verneed), 1, 1, 4, 0)
    elf = bytes(ehdr) + dynstr + verneed + sh_null + sh_str + sh_vn

    out, count = align_verneed(elf)
    assert count == 1, f"expected 1 patch, got {count}"
    assert b"VERS_1.28.2\x00" in out
    assert b"VERS_1.28.0" not in out
    new_hash_in_out = struct.unpack_from("<I", out, verneed_off + 16)[0]
    assert new_hash_in_out == elf_hash(b"VERS_1.28.2")
    print("[SELF-TEST] align_ort_128 ELF64 Verneed alignment passed!")
    return 0


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="对齐 ORT 1.28.0 JNI 的 ELF64 Vernaux 符号版本")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--in", dest="src", help="输入 libonnxruntime4j_jni.so")
    ap.add_argument("--out", dest="dst", help="输出对齐后的 libonnxruntime4j_jni.so")
    ap.add_argument("--from-ver", default="VERS_1.28.0")
    ap.add_argument("--to-ver", default="VERS_1.28.2")
    args = ap.parse_args(argv)

    if args.self_test:
        return run_self_test()
    if not args.src or not args.dst:
        ap.error("请提供 --in 与 --out，或使用 --self-test")

    src = pathlib.Path(args.src)
    dst = pathlib.Path(args.dst)
    out_bytes, count = align_verneed(src.read_bytes(), args.from_ver.encode(), args.to_ver.encode())
    if count != 1:
        raise SystemExit(f"预期修改 1 处 Vernaux，实际修改 {count} 处，中止写入")
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(out_bytes)
    print(f"已对齐 {src.name} -> {dst} ({args.from_ver} -> {args.to_ver}, {count} 处)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

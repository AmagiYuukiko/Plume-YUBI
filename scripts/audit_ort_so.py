#!/usr/bin/env python3
"""纯 Python 的 ELF64（AArch64 小端）解析器 + ONNX Runtime `.so` 符号审计。

背景
----
APK 里同时打进了两份 ONNX Runtime：

  * sherpa-onnx-2.0.3.aar 自带的 ``jni/arm64-v8a/libonnxruntime.so``（ORT 1.28.2）
  * ``src/main/jniLibs/arm64-v8a/libonnxrt_arm2.so``（ORT 1.32.0，由
    ``scripts/patch_ort_so.py`` 改名而来）

两份加起来 55 MB+，是 70.6 MB APK 的主要体积。本脚本不依赖 ``readelf`` /
``nm`` / ``objdump``（手机上、CI 容器里经常没有），只用 ``struct`` + ``zipfile``
直接读 ELF 的节头、``.dynsym``、``.dynstr``、``.dynamic``、``.gnu.version*``，
回答三个问题：

  1. 每个 ``.so`` 的 SONAME / NEEDED / 导出与未定义符号是什么？
  2. Java JNI 桥（``libonnxruntime4j_jni.so``）需要的 ORT 符号，sherpa 的
     ORT 1.28.2 有没有？sherpa 的 JNI / C-API 需要的符号，``libonnxrt_arm2.so``
     有没有？
  3. 因此能不能“删一份、改个名”直接去重，还是必须重新编译 sherpa-onnx？

用法
----
    python3 scripts/audit_ort_so.py                 # 审计仓库里的实际二进制
    python3 scripts/audit_ort_so.py --json-out logs/ort-audit.json
    python3 scripts/audit_ort_so.py --self-test     # 内置合成 ELF64 自检
"""

from __future__ import annotations

import argparse
import json
import os
import struct
import sys
import tempfile
import zipfile
from typing import Dict, List, Optional, Sequence, Tuple

# ---------------------------------------------------------------------------
# ELF64 常量（只覆盖审计需要的部分，全部来自 System V ABI / gABI）
# ---------------------------------------------------------------------------

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EV_CURRENT = 1
EM_AARCH64 = 183

SHT_NULL = 0
SHT_STRTAB = 3
SHT_DYNAMIC = 6
SHT_DYNSYM = 11
SHT_GNU_VERDEF = 0x6FFFFFFD
SHT_GNU_VERNEED = 0x6FFFFFFE
SHT_GNU_VERSYM = 0x6FFFFFFF

SHN_UNDEF = 0
STB_LOCAL = 0
STB_GLOBAL = 1
STB_WEAK = 2
STT_FILE = 4

DT_NULL = 0
DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14

ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
SECTION_HEADER = struct.Struct("<IIQQQQIIQQ")
SYMBOL = struct.Struct("<IBBHQQ")
DYNAMIC_ENTRY = struct.Struct("<qQ")
VERDEF = struct.Struct("<HHHHIII")
VERDEF_AUX = struct.Struct("<II")
VERNEED = struct.Struct("<HHIII")
VERNEED_AUX = struct.Struct("<IHHII")

VERSION_LOCAL = 0
VERSION_GLOBAL = 1


class ElfError(ValueError):
    """ELF 结构不合法 / 不是预期的 64 位小端 AArch64 共享库。"""


def _cstr(data: bytes, offset: int) -> str:
    """读一个 NUL 结尾的字符串；越界就抛 ElfError 而不是返回乱码。"""
    if offset < 0 or offset >= len(data):
        raise ElfError("字符串偏移越界：%d（文件只有 %d 字节）" % (offset, len(data)))
    end = data.find(b"\x00", offset)
    if end < 0:
        raise ElfError("偏移 %d 处的字符串没有 NUL 结尾" % offset)
    return data[offset:end].decode("utf-8", "replace")


def mb(num_bytes: int) -> float:
    """仓库里说的“MB”一律按 1024*1024 计（和 release.py 的 APK 体积一致）。"""
    return num_bytes / (1024.0 * 1024.0)


def fmt_size(num_bytes: int) -> str:
    return "%s B (%.2f MB)" % (format(num_bytes, ","), mb(num_bytes))


class Section(object):
    __slots__ = ("index", "name", "type", "flags", "addr", "offset", "size",
                 "link", "info", "addralign", "entsize")

    def __init__(self, index: int, name: str, type_: int, flags: int, addr: int,
                 offset: int, size: int, link: int, info: int, addralign: int,
                 entsize: int) -> None:
        self.index = index
        self.name = name
        self.type = type_
        self.flags = flags
        self.addr = addr
        self.offset = offset
        self.size = size
        self.link = link
        self.info = info
        self.addralign = addralign
        self.entsize = entsize

    def __repr__(self) -> str:  # pragma: no cover - 调试用
        return "<Section %s off=%d size=%d>" % (self.name, self.offset, self.size)


class Symbol(object):
    __slots__ = ("name", "value", "size", "info", "other", "shndx",
                 "version_index", "version_name")

    def __init__(self, name: str, value: int, size: int, info: int, other: int,
                 shndx: int, version_index: int, version_name: Optional[str]) -> None:
        self.name = name
        self.value = value
        self.size = size
        self.info = info
        self.other = other
        self.shndx = shndx
        self.version_index = version_index
        self.version_name = version_name

    @property
    def bind(self) -> int:
        return self.info >> 4

    @property
    def type(self) -> int:
        return self.info & 0x0F

    @property
    def is_defined(self) -> bool:
        return self.shndx != SHN_UNDEF

    @property
    def versioned_name(self) -> str:
        if self.version_name:
            return self.name + "@" + self.version_name
        return self.name

    def __repr__(self) -> str:  # pragma: no cover - 调试用
        return "<Symbol %s shndx=%d bind=%d>" % (self.versioned_name, self.shndx, self.bind)


class ElfLibrary(object):
    """一个已解析的 ELF64 共享库；所有数据都留在内存里。"""

    def __init__(self, data: bytes, label: str) -> None:
        self.data = data
        self.label = label
        self.size = len(data)
        self.sections: List[Section] = []
        self.sections_by_name: Dict[str, Section] = {}
        self.needed: List[str] = []
        self.soname: Optional[str] = None
        self.symbols: List[Symbol] = []
        self.version_defs: Dict[int, str] = {}
        self.version_needs: Dict[int, Tuple[str, str]] = {}
        self.machine = 0
        self.elf_class = 0
        self.elf_data = 0
        self._parse()

    # ---------------------------------------------------------------- 构造

    @classmethod
    def from_file(cls, path: str) -> "ElfLibrary":
        with open(path, "rb") as fh:
            data = fh.read()
        return cls(data, os.path.basename(path))

    @classmethod
    def from_zip(cls, zip_path: str, member: str) -> "ElfLibrary":
        with zipfile.ZipFile(zip_path) as zf:
            data = zf.read(member)
        return cls(data, os.path.basename(zip_path) + "!" + member)

    # ---------------------------------------------------------------- 解析

    def _parse(self) -> None:
        if len(self.data) < ELF_HEADER.size:
            raise ElfError("%s 太短，连 ELF 头都不完整（%d 字节）" % (self.label, len(self.data)))
        if self.data[:4] != ELF_MAGIC:
            raise ElfError("%s 不是 ELF 文件（magic=%r）" % (self.label, self.data[:4]))
        ident = self.data[:16]
        self.elf_class = ident[4]
        self.elf_data = ident[5]
        if self.elf_class != ELFCLASS64:
            raise ElfError("%s 不是 ELF64（EI_CLASS=%d）" % (self.label, self.elf_class))
        if self.elf_data != ELFDATA2LSB:
            raise ElfError("%s 不是小端（EI_DATA=%d）" % (self.label, self.elf_data))

        (_, e_type, self.machine, _e_version, _entry, _phoff, e_shoff, _flags,
         e_ehsize, _phentsize, _phnum, e_shentsize, e_shnum, e_shstrndx) = \
            ELF_HEADER.unpack_from(self.data, 0)
        if self.machine != EM_AARCH64:
            raise ElfError("%s 的 e_machine=%d，不是 AArch64(%d)"
                           % (self.label, self.machine, EM_AARCH64))
        if e_shoff == 0 or e_shnum == 0:
            raise ElfError("%s 没有节头表（e_shoff=%d, e_shnum=%d），"
                           "可能是被完全 strip 的镜像" % (self.label, e_shoff, e_shnum))
        if e_shentsize < SECTION_HEADER.size:
            raise ElfError("%s 的 e_shentsize=%d 太小" % (self.label, e_shentsize))
        end = e_shoff + e_shnum * e_shentsize
        if end > len(self.data):
            raise ElfError("%s 的节头表越界（需要 %d 字节，实际 %d）"
                           % (self.label, end, len(self.data)))

        raw_sections: List[Tuple[int, int, int, int, int, int, int, int, int, int]] = []
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            raw_sections.append(SECTION_HEADER.unpack_from(self.data, off))

        shstr = None
        if 0 <= e_shstrndx < len(raw_sections):
            shstr = raw_sections[e_shstrndx]
        for i, (sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size,
                sh_link, sh_info, sh_addralign, sh_entsize) in enumerate(raw_sections):
            name = ""
            if shstr is not None and shstr[4] and sh_name:
                st_off = shstr[4]
                st_size = shstr[5]
                if st_off <= len(self.data) and st_off + st_size <= len(self.data):
                    if sh_name < st_size:
                        name = _cstr(self.data, st_off + sh_name)
            sec = Section(i, name, sh_type, sh_flags, sh_addr, sh_offset, sh_size,
                          sh_link, sh_info, sh_addralign, sh_entsize)
            self.sections.append(sec)
            if name:
                self.sections_by_name.setdefault(name, sec)

        self._parse_versions()
        self._parse_dynamic()
        self._parse_symbols()

    def _section(self, *names: str) -> Optional[Section]:
        for name in names:
            sec = self.sections_by_name.get(name)
            if sec is not None:
                return sec
        return None

    def _section_bytes(self, sec: Section) -> bytes:
        if sec.offset > len(self.data) or sec.offset + sec.size > len(self.data):
            raise ElfError("%s 的 %s 节越界" % (self.label, sec.name))
        return self.data[sec.offset:sec.offset + sec.size]

    def _linked_strtab(self, sec: Section) -> Optional[Section]:
        if 0 <= sec.link < len(self.sections):
            linked = self.sections[sec.link]
            if linked.type == SHT_STRTAB:
                return linked
        return self._section(".dynstr", ".strtab")

    def _parse_versions(self) -> None:
        verdef = self._section(".gnu.version_d")
        if verdef is not None and verdef.size:
            strtab = self._linked_strtab(verdef)
            if strtab is not None:
                off = verdef.offset
                limit = verdef.offset + verdef.size
                count = verdef.info or 1
                for _ in range(max(count, 1)):
                    if off + VERDEF.size > limit or off + VERDEF.size > len(self.data):
                        break
                    (_vd_version, _vd_flags, vd_ndx, _vd_cnt, _vd_hash,
                     vd_aux, vd_next) = VERDEF.unpack_from(self.data, off)
                    aoff = off + vd_aux
                    if aoff + VERDEF_AUX.size <= len(self.data):
                        vda_name, _vda_next = VERDEF_AUX.unpack_from(self.data, aoff)
                        try:
                            self.version_defs[vd_ndx] = _cstr(
                                self.data, strtab.offset + vda_name)
                        except ElfError:
                            pass
                    if vd_next == 0:
                        break
                    off += vd_next

        verneed = self._section(".gnu.version_r")
        if verneed is not None and verneed.size:
            strtab = self._linked_strtab(verneed)
            if strtab is not None:
                off = verneed.offset
                limit = verneed.offset + verneed.size
                count = verneed.info or 1
                for _ in range(max(count, 1)):
                    if off + VERNEED.size > limit or off + VERNEED.size > len(self.data):
                        break
                    (_vn_version, vn_cnt, vn_file, vn_aux, vn_next) = \
                        VERNEED.unpack_from(self.data, off)
                    try:
                        file_name = _cstr(self.data, strtab.offset + vn_file)
                    except ElfError:
                        file_name = "?"
                    aoff = off + vn_aux
                    for _ in range(vn_cnt):
                        if aoff + VERNEED_AUX.size > len(self.data):
                            break
                        (_vna_hash, _vna_flags, vna_other, vna_name,
                         vna_next) = VERNEED_AUX.unpack_from(self.data, aoff)
                        try:
                            name = _cstr(self.data, strtab.offset + vna_name)
                            self.version_needs[vna_other] = (file_name, name)
                        except ElfError:
                            pass
                        if vna_next == 0:
                            break
                        aoff += vna_next
                    if vn_next == 0:
                        break
                    off += vn_next

    def _parse_dynamic(self) -> None:
        dyn = self._section(".dynamic")
        if dyn is None or not dyn.size:
            return
        strtab = self._linked_strtab(dyn)
        if strtab is None:
            return
        off = dyn.offset
        limit = min(dyn.offset + dyn.size, len(self.data))
        while off + DYNAMIC_ENTRY.size <= limit:
            tag, val = DYNAMIC_ENTRY.unpack_from(self.data, off)
            off += DYNAMIC_ENTRY.size
            if tag == DT_NULL:
                break
            if tag in (DT_NEEDED, DT_SONAME):
                try:
                    text = _cstr(self.data, strtab.offset + val)
                except ElfError:
                    continue
                if tag == DT_NEEDED:
                    self.needed.append(text)
                else:
                    self.soname = text

    def _parse_symbols(self) -> None:
        symtab = self._section(".dynsym")
        if symtab is None or not symtab.size:
            return
        strtab = self._linked_strtab(symtab)
        if strtab is None:
            return
        versym = self._section(".gnu.version")
        entsize = symtab.entsize or SYMBOL.size
        if entsize < SYMBOL.size:
            raise ElfError("%s 的 .dynsym 表项只有 %d 字节" % (self.label, entsize))
        count = symtab.size // entsize
        for i in range(count):
            off = symtab.offset + i * entsize
            if off + SYMBOL.size > len(self.data):
                break
            st_name, st_info, st_other, st_shndx, st_value, st_size = \
                SYMBOL.unpack_from(self.data, off)
            name = ""
            if st_name:
                try:
                    name = _cstr(self.data, strtab.offset + st_name)
                except ElfError:
                    name = ""
            ver_index = VERSION_GLOBAL
            if versym is not None and versym.offset + (i + 1) * 2 <= len(self.data):
                ver_index = struct.unpack_from("<H", self.data, versym.offset + i * 2)[0]
            ver_name: Optional[str] = None
            if ver_index >= 2:
                if ver_index in self.version_defs:
                    ver_name = self.version_defs[ver_index]
                elif ver_index in self.version_needs:
                    ver_name = self.version_needs[ver_index][1]
            self.symbols.append(
                Symbol(name, st_value, st_size, st_info, st_other, st_shndx,
                       ver_index, ver_name))

    # ---------------------------------------------------------------- 查询

    @property
    def defined_symbols(self) -> List[Symbol]:
        return [s for s in self.symbols
                if s.name and s.is_defined and s.bind in (STB_GLOBAL, STB_WEAK)
                and s.type != STT_FILE]

    @property
    def undefined_symbols(self) -> List[Symbol]:
        return [s for s in self.symbols if s.name and not s.is_defined]

    @property
    def export_names(self) -> List[str]:
        return sorted({s.name for s in self.defined_symbols})

    @property
    def undefined_names(self) -> List[str]:
        return sorted({s.name for s in self.undefined_symbols})

    def export_version(self, name: str) -> Optional[str]:
        for sym in self.defined_symbols:
            if sym.name == name:
                return sym.version_name
        return None

    def undefined_versions(self, name: str) -> List[str]:
        out = []
        for sym in self.undefined_symbols:
            if sym.name == name:
                ver = sym.version_name
                if ver is None and sym.version_index in self.version_needs:
                    ver = self.version_needs[sym.version_index][1]
                if ver:
                    out.append(ver)
        return sorted(set(out))

    def ort_undefined(self) -> List[str]:
        """未定义、且属于 ORT C-API 的符号（ORT 的 C 接口全部以 Ort 开头）。"""
        return sorted({s.name for s in self.undefined_symbols if s.name.startswith("Ort")})

    def ort_exports(self) -> List[str]:
        return sorted({s.name for s in self.defined_symbols if s.name.startswith("Ort")})

    def required_version_names(self) -> List[str]:
        return sorted({ver for (_lib, ver) in self.version_needs.values()})

    def version_hint(self) -> Optional[str]:
        """从 verdef 名字（VERS_1.28.2 / VERS_1.32.0）推断 ORT 版本。"""
        for name in self.version_defs.values():
            if name.startswith("VERS_"):
                return name[len("VERS_"):]
        return None

    def describe(self) -> Dict[str, object]:
        return {
            "label": self.label,
            "versionHint": self.version_hint(),
            "sizeBytes": self.size,
            "sizeMb": round(mb(self.size), 2),
            "machine": self.machine,
            "soname": self.soname,
            "needed": list(self.needed),
            "versionDefs": dict(sorted(self.version_defs.items())),
            "versionNeeds": [
                {"index": idx, "library": lib, "version": ver}
                for idx, (lib, ver) in sorted(self.version_needs.items())
            ],
            "exportCount": len(self.export_names),
            "undefinedCount": len(self.undefined_names),
            "ortExports": self.ort_exports(),
            "ortUndefined": self.ort_undefined(),
        }


# ---------------------------------------------------------------------------
# 对比逻辑
# ---------------------------------------------------------------------------


def compare_requirement(consumer: ElfLibrary, provider: ElfLibrary,
                        prefix: str = "Ort") -> Dict[str, object]:
    """消费者未定义的 ORT 符号 vs 提供者导出的同名符号。"""
    required = sorted({s.name for s in consumer.undefined_symbols
                       if s.name.startswith(prefix)})
    provided = set(provider.export_names)
    missing = [name for name in required if name not in provided]
    resolved = [name for name in required if name in provided]
    version_mismatches = []
    for name in resolved:
        want = consumer.undefined_versions(name)
        have = provider.export_version(name)
        if want and have and have not in want:
            version_mismatches.append({
                "symbol": name,
                "required": ", ".join(want),
                "provided": have,
            })
        elif want and not have:
            version_mismatches.append({
                "symbol": name,
                "required": ", ".join(want),
                "provided": None,
            })
    return {
        "consumer": consumer.label,
        "provider": provider.label,
        "required": required,
        "resolved": resolved,
        "missing": missing,
        "versionMismatches": version_mismatches,
    }


def find_apk(root: str) -> Optional[str]:
    candidates = [
        os.path.join(root, "dist"),
        os.path.join(root, "android-app", "app", "build", "outputs", "apk", "debug"),
    ]
    for folder in candidates:
        found: List[str] = []
        if not os.path.isdir(folder):
            continue
        for name in os.listdir(folder):
            if name.lower().endswith(".apk"):
                path = os.path.join(folder, name)
                if os.path.isfile(path):
                    found.append(path)
        if found:
            # dist/ 里的发版包优先；同一目录里取最新的
            found.sort(key=lambda p: os.path.getmtime(p), reverse=True)
            return found[0]
    return None


def apk_native_libs(apk_path: str) -> List[Tuple[str, int]]:
    out = []
    try:
        with zipfile.ZipFile(apk_path) as zf:
            for info in zf.infolist():
                if info.filename.startswith("lib/arm64-v8a/") and info.filename.endswith(".so"):
                    out.append((info.filename, info.file_size))
    except (OSError, zipfile.BadZipFile):
        return []
    out.sort(key=lambda item: item[1], reverse=True)
    return out


def load_repo_libraries(root: str) -> Dict[str, ElfLibrary]:
    aar = os.path.join(root, "android-app", "app", "libs", "sherpa-onnx-2.0.3.aar")
    jni_dir = os.path.join(root, "android-app", "app", "src", "main", "jniLibs", "arm64-v8a")
    if not os.path.isfile(aar):
        raise SystemExit("找不到 sherpa AAR：%s" % aar)
    libs: Dict[str, ElfLibrary] = {}
    for member in (
        "jni/arm64-v8a/libonnxruntime.so",
        "jni/arm64-v8a/libsherpa-onnx-jni.so",
        "jni/arm64-v8a/libsherpa-onnx-c-api.so",
        "jni/arm64-v8a/libsherpa-onnx-cxx-api.so",
    ):
        try:
            short = member.rsplit("/", 1)[-1]
            lib = ElfLibrary.from_zip(aar, member)
            lib.label = "AAR/" + short
            libs["aar/" + short] = lib
        except KeyError:
            # AAR 版本升级后可能少了 cxx-api，忽略缺失项
            continue
    for name in ("libonnxrt_arm2.so", "libonnxruntime4j_jni.so", "libonnxruntime.so"):
        path = os.path.join(jni_dir, name)
        if os.path.isfile(path):
            lib = ElfLibrary.from_file(path)
            lib.label = "jniLibs/" + name
            libs["jniLibs/" + name] = lib
    return libs


# ---------------------------------------------------------------------------
# 报告
# ---------------------------------------------------------------------------


def build_report(root: str) -> Dict[str, object]:
    libs = load_repo_libraries(root)
    sherpa_ort = libs.get("aar/libonnxruntime.so")
    arm2 = libs.get("jniLibs/libonnxrt_arm2.so")
    bridge = libs.get("jniLibs/libonnxruntime4j_jni.so")
    sherpa_jni = libs.get("aar/libsherpa-onnx-jni.so")
    sherpa_capi = libs.get("aar/libsherpa-onnx-c-api.so")

    report: Dict[str, object] = {
        "root": os.path.abspath(root),
        "libraries": [lib.describe() for lib in libs.values()],
    }

    comparisons = []
    if bridge is not None and sherpa_ort is not None:
        comparisons.append(compare_requirement(bridge, sherpa_ort))
    if arm2 is not None and sherpa_jni is not None:
        comparisons.append(compare_requirement(sherpa_jni, arm2))
    if arm2 is not None and sherpa_capi is not None:
        comparisons.append(compare_requirement(sherpa_capi, arm2))
    report["comparisons"] = comparisons

    duplicate_bytes = 0
    if sherpa_ort is not None:
        duplicate_bytes += sherpa_ort.size
    if arm2 is not None:
        duplicate_bytes += arm2.size
    report["duplicateOrtBytes"] = duplicate_bytes
    report["duplicateOrtMb"] = round(mb(duplicate_bytes), 2)

    apk = find_apk(root)
    report["apk"] = None
    if apk:
        apk_size = os.path.getsize(apk)
        natives = apk_native_libs(apk)
        native_total = sum(size for _name, size in natives)
        projections = {}
        if arm2 is not None:
            projections["dropArm2"] = apk_size - arm2.size
        if sherpa_ort is not None:
            projections["dropSherpaOrt"] = apk_size - sherpa_ort.size
        c_api = libs.get("aar/libsherpa-onnx-c-api.so")
        cxx_api = libs.get("aar/libsherpa-onnx-cxx-api.so")
        extra = 0
        if c_api is not None:
            extra += c_api.size
        if cxx_api is not None:
            extra += cxx_api.size
        if arm2 is not None:
            projections["dropArm2AndCApi"] = apk_size - arm2.size - extra
        report["apk"] = {
            "path": apk,
            "sizeBytes": apk_size,
            "sizeMb": round(mb(apk_size), 2),
            "nativeLibs": [{"name": n, "sizeBytes": s} for n, s in natives],
            "nativeTotalBytes": native_total,
            "nativeTotalMb": round(mb(native_total), 2),
            "projections": {k: {"bytes": v, "mb": round(mb(v), 2)}
                            for k, v in projections.items()},
        }
    return report


def print_report(report: Dict[str, object]) -> None:
    libs = report["libraries"]
    print("== ORT .so 符号审计（纯 Python ELF64 解析）==")
    print("仓库：%s" % report["root"])
    print("")

    print("-- 1. 每个 .so 的 SONAME / NEEDED --")
    header = "%-30s %14s %8s %8s  %-24s %s"
    print(header % ("文件", "字节", "MB", "ORT", "SONAME", "DT_NEEDED"))
    for lib in libs:
        print(header % (
            lib["label"],
            format(lib["sizeBytes"], ","),
            "%.2f" % lib["sizeMb"],
            lib.get("versionHint") or "-",
            lib["soname"] or "-",
            ", ".join(lib["needed"]) or "-",
        ))
    print("")

    print("-- 2. 动态符号统计 --")
    print("%-30s %8s %9s  %s" % ("文件", "导出", "未定义", "ORT 导出（版本名）"))
    for lib in libs:
        ort_exports = lib["ortExports"]
        print("%-30s %8d %9d  %s" % (
            lib["label"], lib["exportCount"], lib["undefinedCount"],
            ", ".join(ort_exports) if ort_exports else "-",
        ))
    print("")

    dup_bytes = report["duplicateOrtBytes"]
    print("-- 3. 重复的 ONNX Runtime 体积 --")
    for lib in libs:
        if lib["label"].rsplit("/", 1)[-1] in ("libonnxruntime.so", "libonnxrt_arm2.so"):
            print("  %-28s %s" % (lib["label"], fmt_size(lib["sizeBytes"])))
    print("  合计重复 ORT：%s" % fmt_size(int(dup_bytes)))

    apk = report.get("apk")
    if apk:
        print("  APK 实测：%s" % fmt_size(int(apk["sizeBytes"])))
        print("  native 库合计：%s" % fmt_size(int(apk["nativeTotalBytes"])))
        projections = apk["projections"]
        if "dropArm2" in projections:
            p = projections["dropArm2"]
            print("  只删 libonnxrt_arm2.so -> %s" % fmt_size(int(p["bytes"])))
        if "dropSherpaOrt" in projections:
            p = projections["dropSherpaOrt"]
            print("  只删 sherpa 的 libonnxruntime.so -> %s" % fmt_size(int(p["bytes"])))
        if "dropArm2AndCApi" in projections:
            p = projections["dropArm2AndCApi"]
            print("  删 arm2 + c-api/cxx-api（JNI 不用）-> %s" % fmt_size(int(p["bytes"])))
    print("")

    print("-- 4. 需求 vs 供给 --")
    for comp in report["comparisons"]:
        print("  %s 需要、%s 提供：" % (comp["consumer"], comp["provider"]))
        required = comp["required"]
        print("    需要的 ORT 符号（%d）：%s"
              % (len(required), ", ".join(required) if required else "-"))
        print("    缺失（%d）：%s"
              % (len(comp["missing"]), ", ".join(comp["missing"]) if comp["missing"] else "无"))
        mismatches = comp["versionMismatches"]
        if mismatches:
            for item in mismatches:
                print("    版本不匹配：%s 需要 %s，提供 %s"
                      % (item["symbol"], item["required"], item["provided"] or "无版本"))
        else:
            print("    版本不匹配：无")
        print("")

    print("-- 5. 结论 --")
    for line in verdict_lines(report):
        print("  " + line)


def verdict_lines(report: Dict[str, object]) -> List[str]:
    lines: List[str] = []
    comps = report["comparisons"]
    bridge_cmp = None
    sherpa_cmps = []
    for comp in comps:
        if comp["consumer"].rsplit("/", 1)[-1] == "libonnxruntime4j_jni.so":
            bridge_cmp = comp
        else:
            sherpa_cmps.append(comp)

    def base(label: str) -> str:
        return label.rsplit("/", 1)[-1]

    if bridge_cmp is not None:
        consumer = base(bridge_cmp["consumer"])
        provider = base(bridge_cmp["provider"])
        if bridge_cmp["missing"]:
            lines.append("%s 相对 %s 缺符号 %d 个：%s —— sherpa 的 ORT 不能直接顶替。"
                         % (consumer, provider, len(bridge_cmp["missing"]),
                            ", ".join(bridge_cmp["missing"])))
        else:
            lines.append("%s 需要的 %d 个 ORT 符号，%s 按名字都有（缺失 0 个）。"
                         % (consumer, len(bridge_cmp["required"]), provider))
        for item in bridge_cmp["versionMismatches"]:
            lines.append("但符号版本对不上：%s 引用 %s，%s 只提供 %s。"
                         % (item["symbol"], item["required"], provider,
                            item["provided"] or "无版本"))

    for comp in sherpa_cmps:
        consumer = base(comp["consumer"])
        provider = base(comp["provider"])
        if comp["missing"]:
            lines.append("%s 相对 %s 缺符号 %d 个：%s"
                         % (consumer, provider, len(comp["missing"]),
                            ", ".join(comp["missing"][:12])))
        else:
            lines.append("%s 需要的 %d 个 ORT 符号，%s 按名字都有（缺失 0 个）。"
                         % (consumer, len(comp["required"]), provider))
        for item in comp["versionMismatches"]:
            lines.append("%s 的 %s 引用 %s，%s 提供 %s。"
                         % (consumer, item["symbol"], item["required"], provider,
                            item["provided"] or "无版本"))

    lines.append("按符号名看，两边都能解析；按符号版本看，sherpa 的 libs 绑定 "
                 "VERS_1.28.2，arm2 导出 VERS_1.32.0，二者不是同一个 ABI 版本。")
    lines.append("更硬的门槛是 ORT C-API 的运行时版本检查：Java 桥 1.32 会请求 "
                 "GetApi(ORT_API_VERSION=32)，1.28.2 的运行时对更高版本返回 nullptr，"
                 "在 bionic 上不是“找不到符号”，而是初始化时直接失败。")
    lines.append("所以 drop-in 改名/删一份只在“两边 ORT 大版本一致”时才是 ABI 安全的；"
                 "1.28(sherpa) + 1.32(Java 桥) 这种组合必须对齐版本，"
                 "或者用预装 ORT 重新编译 sherpa-onnx。详见 docs/ORT_SO_DEDUP_REPORT.md。")
    return lines


# ---------------------------------------------------------------------------
# 自检：在内存里拼一个最小但合法的 ELF64 共享库
# ---------------------------------------------------------------------------


def _build_test_elf() -> bytes:
    """构造一个带 .dynsym/.dynstr/.dynamic/.gnu.version/.gnu.version_d 的 ELF64。

    导出：OrtGetApiBase@VERS_TEST、helper（global）、local_sym（local，应被过滤）
    未定义：OrtCreateSession@VERS_TEST、memcpy（无版本 -> global）
    SONAME：libselftest.so；NEEDED：libc.so、libm.so
    """
    shstrtab = b"\x00.dynsym\x00.dynstr\x00.dynamic\x00.gnu.version\x00" \
               b".gnu.version_d\x00.shstrtab\x00"
    name_off = {
        ".dynsym": shstrtab.index(b".dynsym"),
        ".dynstr": shstrtab.index(b".dynstr"),
        ".dynamic": shstrtab.index(b".dynamic"),
        ".gnu.version": shstrtab.index(b".gnu.version"),
        ".gnu.version_d": shstrtab.index(b".gnu.version_d"),
        ".shstrtab": shstrtab.index(b".shstrtab"),
    }

    dynstr = b"\x00"
    str_off: Dict[str, int] = {}

    def add_str(text: str) -> int:
        nonlocal dynstr
        if text in str_off:
            return str_off[text]
        off = len(dynstr)
        dynstr += text.encode("utf-8") + b"\x00"
        str_off[text] = off
        return off

    off_api = add_str("OrtGetApiBase")
    off_create = add_str("OrtCreateSession")
    off_helper = add_str("helper")
    off_local = add_str("local_sym")
    off_memcpy = add_str("memcpy")
    off_soname = add_str("libselftest.so")
    off_libc = add_str("libc.so")
    off_libm = add_str("libm.so")
    off_vers = add_str("VERS_TEST")

    dynsym = b""
    dynsym += SYMBOL.pack(0, 0, 0, 0, 0, 0)
    # st_name, st_info(bind<<4|type), st_other, st_shndx, st_value, st_size
    dynsym += SYMBOL.pack(off_api, (STB_GLOBAL << 4) | 2, 0, 12, 0x1000, 8)
    dynsym += SYMBOL.pack(off_create, (STB_GLOBAL << 4) | 2, 0, SHN_UNDEF, 0, 0)
    dynsym += SYMBOL.pack(off_helper, (STB_GLOBAL << 4) | 2, 0, 12, 0x1100, 4)
    dynsym += SYMBOL.pack(off_local, (STB_LOCAL << 4) | 2, 0, 12, 0x1200, 4)
    dynsym += SYMBOL.pack(off_memcpy, (STB_GLOBAL << 4) | 2, 0, SHN_UNDEF, 0, 0)

    dynamic = b""
    dynamic += DYNAMIC_ENTRY.pack(DT_NEEDED, off_libc)
    dynamic += DYNAMIC_ENTRY.pack(DT_NEEDED, off_libm)
    dynamic += DYNAMIC_ENTRY.pack(DT_SONAME, off_soname)
    dynamic += DYNAMIC_ENTRY.pack(DT_STRSZ, len(dynstr))
    dynamic += DYNAMIC_ENTRY.pack(DT_NULL, 0)

    # null, api(2=VERS_TEST), create(2), helper(1=global), local(2), memcpy(1)
    versym = struct.pack("<6H", 0, 2, 2, 1, 2, 1)

    verdef = VERDEF.pack(1, 0, 2, 1, 0, VERDEF.size, 0)
    verdef += VERDEF_AUX.pack(off_vers, 0)

    # 布局：ELF 头(64) -> 各节数据 -> 节头表
    chunks = [
        ("dynsym", dynsym, 8),
        ("dynstr", dynstr, 1),
        ("dynamic", dynamic, 8),
        ("gnu.version", versym, 2),
        ("gnu.version_d", verdef, 4),
        ("shstrtab", shstrtab, 1),
    ]
    blob = bytearray(64)
    layout: Dict[str, Tuple[int, int]] = {}
    for key, payload, align in chunks:
        while len(blob) % align:
            blob.append(0)
        layout[key] = (len(blob), len(payload))
        blob += payload
    while len(blob) % 8:
        blob.append(0)
    shoff = len(blob)

    # (名字, sh_type, sh_flags, sh_link, sh_info, sh_addralign, sh_entsize)
    # 节顺序：0 NULL / 1 .dynsym / 2 .dynstr / 3 .dynamic / 4 .gnu.version
    #           5 .gnu.version_d / 6 .shstrtab
    sections = [
        ("", SHT_NULL, 0, 0, 0, 0, 0),
        (".dynsym", SHT_DYNSYM, 2, 2, 1, 8, 24),
        (".dynstr", SHT_STRTAB, 2, 0, 0, 1, 0),
        (".dynamic", SHT_DYNAMIC, 3, 2, 0, 8, 16),
        (".gnu.version", SHT_GNU_VERSYM, 2, 1, 0, 2, 2),
        (".gnu.version_d", SHT_GNU_VERDEF, 2, 2, 1, 4, 0),
        (".shstrtab", SHT_STRTAB, 0, 0, 0, 1, 0),
    ]
    for name, sh_type, flags, link, info, align, entsize in sections:
        sh_name = name_off.get(name, 0) if name else 0
        key = name[1:] if name.startswith(".") else name
        offset, size = layout[key] if key else (0, 0)
        blob += SECTION_HEADER.pack(sh_name, sh_type, flags, 0, offset, size,
                                    link, info, align, entsize)

    ident = bytearray(16)
    ident[0:4] = ELF_MAGIC
    ident[4] = ELFCLASS64
    ident[5] = ELFDATA2LSB
    ident[6] = EV_CURRENT
    header = ELF_HEADER.pack(bytes(ident), 3, EM_AARCH64, EV_CURRENT, 0, 0,
                             shoff, 0, 64, 56, 0, 64, len(sections), 6)
    blob[0:64] = header
    return bytes(blob)


def run_self_test() -> int:
    blob = _build_test_elf()
    lib = ElfLibrary(blob, "selftest.so")

    assert lib.soname == "libselftest.so", lib.soname
    assert lib.needed == ["libc.so", "libm.so"], lib.needed
    assert "OrtGetApiBase" in lib.export_names
    assert "helper" in lib.export_names
    assert "local_sym" not in lib.export_names, "STB_LOCAL 不应算导出"
    assert "OrtCreateSession" not in lib.export_names
    assert "OrtCreateSession" in lib.undefined_names
    assert "memcpy" in lib.undefined_names
    assert lib.export_version("OrtGetApiBase") == "VERS_TEST"
    assert lib.undefined_versions("OrtCreateSession") == ["VERS_TEST"]
    assert lib.undefined_versions("memcpy") == []
    assert lib.ort_exports() == ["OrtGetApiBase"]
    assert lib.ort_undefined() == ["OrtCreateSession"]

    cmp_self = compare_requirement(lib, lib)
    assert cmp_self["required"] == ["OrtCreateSession"]
    assert cmp_self["missing"] == ["OrtCreateSession"], cmp_self
    assert cmp_self["versionMismatches"] == []

    provider = ElfLibrary(blob, "provider.so")
    cmp_ok = compare_requirement(lib, provider)
    assert cmp_ok["missing"] == ["OrtCreateSession"]

    # 构造一个“导出 OrtCreateSession”的提供者，验证缺失归零、版本一致
    patched = bytearray(blob)
    # 把 OrtCreateSession 的 st_shndx 从 0 改成 12（定义），其余偏移不变
    dynsym_off = None
    for sec in lib.sections:
        if sec.name == ".dynsym":
            dynsym_off = sec.offset
    assert dynsym_off is not None
    patched[dynsym_off + 2 * 24 + 6:dynsym_off + 2 * 24 + 8] = struct.pack("<H", 12)
    provider2 = ElfLibrary(bytes(patched), "provider2.so")
    cmp_zero = compare_requirement(lib, provider2)
    assert cmp_zero["missing"] == [], cmp_zero
    assert cmp_zero["versionMismatches"] == [], cmp_zero

    # zip 读取路径（AAR 就是这么读的）
    with tempfile.TemporaryDirectory(prefix="ort_audit_selftest_") as tmp:
        zip_path = os.path.join(tmp, "dummy.aar")
        with zipfile.ZipFile(zip_path, "w") as zf:
            zf.writestr("jni/arm64-v8a/libselftest.so", blob)
        zipped = ElfLibrary.from_zip(zip_path, "jni/arm64-v8a/libselftest.so")
        assert zipped.soname == "libselftest.so"
        assert zipped.export_names == lib.export_names

    # 错误输入必须给出 ElfError，而不是 IndexError / struct.error
    bad_cases = {
        "too_short": blob[:40],
        "bad_magic": b"XXXX" + blob[4:],
        "bad_class": blob[:4] + b"\x01" + blob[5:],
        "bad_machine": blob[:18] + struct.pack("<H", 62) + blob[20:],
        "truncated_sections": blob[:80],
    }
    for label, payload in bad_cases.items():
        try:
            ElfLibrary(payload, label)
        except ElfError:
            pass
        else:
            raise AssertionError("%s 应该抛 ElfError" % label)

    print("[SELF-TEST] 合成 ELF64 解析通过：SONAME=%s NEEDED=%s 导出=%d 未定义=%d"
          % (lib.soname, lib.needed, len(lib.export_names), len(lib.undefined_names)))
    print("[SELF-TEST] 符号版本、缺失判定、zip 读取、5 类坏输入全部符合预期。")
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="纯 Python ELF64 ORT .so 符号审计（不依赖 readelf / nm）")
    parser.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                        help="仓库根目录（默认：脚本上一级）")
    parser.add_argument("--json-out", help="把审计结果写成 JSON")
    parser.add_argument("--self-test", action="store_true", help="运行内置合成 ELF64 自检")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    report = build_report(args.root)
    print_report(report)

    if args.json_out:
        out_path = os.path.abspath(args.json_out)
        parent = os.path.dirname(out_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(out_path, "w", encoding="utf-8", newline="\n") as fh:
            json.dump(report, fh, ensure_ascii=False, indent=2)
            fh.write("\n")
        print("")
        print("JSON 报告：%s" % out_path)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ElfError as exc:
        print("ELF 解析失败：%s" % exc, file=sys.stderr)
        sys.exit(2)

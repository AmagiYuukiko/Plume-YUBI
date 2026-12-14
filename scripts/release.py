#!/usr/bin/env python3
"""
跨平台发版脚本（macOS / Linux / Windows，纯 Python 标准库）。

用法示例：
  python3 scripts/release.py --no-bump
  python3 scripts/release.py --version 1.7.0 --notes "新增：双语对话引擎支撑" "新增：正式签名发版"
  python3 scripts/release.py --version 1.6.2 --notes "修复：..." --dry-run
"""

from __future__ import annotations

import argparse
import datetime as dt
import glob
import hashlib
import os
import platform
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Dict, List, Optional, Tuple


UTF8_BOM = b"\xef\xbb\xbf"


def read_text_preserve(path: Path) -> Tuple[str, bool, str]:
    raw = path.read_bytes()
    has_bom = raw.startswith(UTF8_BOM)
    payload = raw[len(UTF8_BOM):] if has_bom else raw
    text = payload.decode("utf-8")
    newline = "\r\n" if "\r\n" in text else "\n"
    return text, has_bom, newline


def write_text_preserve(path: Path, text: str, has_bom: bool) -> None:
    payload = text.encode("utf-8")
    if has_bom:
        payload = UTF8_BOM + payload
    path.write_bytes(payload)


def parse_semver(version: str) -> Tuple[int, int, int]:
    parts = version.strip().split(".")
    if len(parts) != 3 or not all(p.isdigit() for p in parts):
        raise ValueError(f"版本号必须是三段 semver（如 1.6.2），收到：{version}")
    return int(parts[0]), int(parts[1]), int(parts[2])


def read_current_version(build_gradle: Path) -> Tuple[str, int]:
    text, _, _ = read_text_preserve(build_gradle)
    m_code = re.search(r"versionCode\s*=\s*(\d+)", text)
    m_name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not m_code or not m_name:
        raise RuntimeError(f"无法从 {build_gradle} 解析 versionCode / versionName")
    return m_name.group(1), int(m_code.group(1))


def unescape_properties_value(val: str) -> str:
    """反转义 Java .properties 值里的 \\\\ 和 \\:。"""
    out: List[str] = []
    i = 0
    while i < len(val):
        if val[i] == "\\" and i + 1 < len(val):
            nxt = val[i + 1]
            if nxt in ("\\", ":", "="):
                out.append(nxt)
                i += 2
                continue
        out.append(val[i])
        i += 1
    return "".join(out)


def find_jdk21() -> Optional[Path]:
    def is_jdk21(java_home: Path) -> bool:
        exe = "java.exe" if platform.system() == "Windows" else "java"
        java_bin = java_home / "bin" / exe
        if not java_bin.is_file():
            return False
        try:
            proc = subprocess.run(
                [str(java_bin), "-version"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=10,
            )
            return bool(re.search(r'version "21\b', proc.stdout or ""))
        except Exception:
            return False

    for env_key in ("YUBI_JDK21_HOME", "JDK21_HOME", "JAVA_HOME"):
        env_home = os.environ.get(env_key, "").strip()
        if env_home:
            p = Path(env_home).expanduser()
            if is_jdk21(p):
                return p

    sys_name = platform.system()
    if sys_name == "Darwin":
        try:
            out = subprocess.check_output(
                ["/usr/libexec/java_home", "-v", "21"],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=10,
            ).strip()
            if out and Path(out).is_dir():
                return Path(out)
        except Exception:
            pass
    elif sys_name == "Windows":
        candidates: List[Path] = []
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            candidates.extend(sorted((Path(local_app) / "Programs" / "Eclipse Adoptium").glob("jdk-21*"), reverse=True))
        candidates.extend([
            *sorted(Path(r"C:\Program Files\Java").glob("jdk-21*"), reverse=True),
            *sorted(Path(r"C:\Program Files\Eclipse Adoptium").glob("jdk-21*"), reverse=True),
            *sorted(Path(r"C:\Program Files\Amazon Corretto").glob("jdk21*"), reverse=True),
        ])
        for c in candidates:
            if is_jdk21(c):
                return c
    else:
        for base in (Path("/usr/lib/jvm"), Path("/opt/java")):
            if base.is_dir():
                for c in sorted(base.glob("*21*"), reverse=True):
                    if is_jdk21(c):
                        return c

    if env_home and Path(env_home).is_dir():
        return Path(env_home)
    return None


def find_android_sdk(android_dir: Path) -> Optional[Path]:
    local_props = android_dir / "local.properties"
    if local_props.is_file():
        text, _, _ = read_text_preserve(local_props)
        for line in text.splitlines():
            s = line.strip()
            if not s or s.startswith("#"):
                continue
            if s.startswith("sdk.dir="):
                raw = unescape_properties_value(s.split("=", 1)[1].strip())
                p = Path(raw).expanduser()
                if p.is_dir():
                    return p

    for env_key in ("YUBI_ANDROID_SDK", "ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key, "").strip()
        if val:
            p = Path(val).expanduser()
            if p.is_dir():
                return p

    home = Path.home()
    sys_name = platform.system()
    candidates: List[Path] = []
    if sys_name == "Darwin":
        candidates.append(home / "Library" / "Android" / "sdk")
    elif sys_name == "Windows":
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            candidates.append(Path(local_app) / "Android" / "Sdk")
        candidates.append(home / "AppData" / "Local" / "Android" / "Sdk")
    else:
        candidates.extend([home / "Android" / "Sdk", Path("/opt/android-sdk")])

    for c in candidates:
        if c.is_dir():
            return c
    return None


def version_sort_key(name: str) -> Tuple[int, ...]:
    nums = [int(x) for x in re.findall(r"\d+", name)]
    return tuple(nums) if nums else (0,)


def find_apksigner(sdk_dir: Optional[Path]) -> Optional[Path]:
    exe_names = ["apksigner.bat", "apksigner"] if platform.system() == "Windows" else ["apksigner"]
    if sdk_dir is not None:
        bt_dir = sdk_dir / "build-tools"
        if bt_dir.is_dir():
            versions = sorted(
                [p for p in bt_dir.iterdir() if p.is_dir()],
                key=lambda p: version_sort_key(p.name),
                reverse=True,
            )
            for ver_dir in versions:
                for exe in exe_names:
                    cand = ver_dir / exe
                    if cand.is_file():
                        return cand
    for exe in exe_names:
        found = shutil.which(exe)
        if found:
            return Path(found)
    return None


class FilePatcher:
    """对同一个文件的多处正则替换做内存链式累加，避免后写覆盖先写。"""

    def __init__(self, root: Path) -> None:
        self.root = root
        self._buf: Dict[Path, Tuple[str, bool, str]] = {}
        self.records: List[Tuple[str, str, int]] = []

    def _load(self, rel: str) -> Tuple[Path, str, bool, str]:
        full = self.root / rel
        if not full.is_file():
            raise FileNotFoundError(f"缺少文件：{rel}")
        if full not in self._buf:
            self._buf[full] = read_text_preserve(full)
        text, bom, nl = self._buf[full]
        return full, text, bom, nl

    def replace_pattern(self, rel: str, pattern: str, replacement: str, label: str) -> None:
        full, text, bom, nl = self._load(rel)
        rx = re.compile(pattern)
        new_text, hits = rx.subn(lambda _m: replacement, text)
        if hits == 0:
            raise RuntimeError(f"在 {rel} 里找不到 {label}（正则：{pattern}），中止以避免半成品。")
        self._buf[full] = (new_text, bom, nl)
        self.records.append((rel, label, hits))

    def insert_changelog(self, rel: str, version: str, code: int, notes: List[str], today: str) -> None:
        full, text, bom, nl = self._load(rel)
        m = re.search(r"^## ", text, flags=re.MULTILINE)
        if not m:
            raise RuntimeError(f"{rel} 里没有二级标题（## ），无法定位插入点")
        formatted_notes = []
        for n in notes:
            s = n.strip()
            if not s:
                continue
            formatted_notes.append(s if re.match(r"^[-*]\s", s) else f"- {s}")
        if not formatted_notes:
            formatted_notes = ["- （待补：这一版改了什么）"]
        note_block = nl.join(formatted_notes)
        entry = f"## {version} — {today}（versionCode {code}）{nl}{nl}{note_block}{nl}{nl}"
        new_text = text[: m.start()] + entry + text[m.start() :]
        self._buf[full] = (new_text, bom, nl)
        self.records.append((rel, "插入新版本节", 1))

    def apply(self, dry_run: bool) -> None:
        for rel, label, hits in self.records:
            tag = "[dry]" if dry_run else "[改]"
            print(f"{tag} {rel:<40} {hits} 处：{label}")
        if not dry_run:
            for full, (text, bom, _nl) in self._buf.items():
                write_text_preserve(full, text, bom)


def compute_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def summarize_unit_tests(android_dir: Path) -> Optional[Tuple[int, int, int, int]]:
    xml_files = sorted(
        glob.glob(str(android_dir / "app" / "build" / "test-results" / "testDebugUnitTest" / "TEST-*.xml"))
    )
    if not xml_files:
        return None
    suites = 0
    tests = 0
    failures = 0
    skipped = 0
    for xf in xml_files:
        root = ET.parse(xf).getroot()
        suites += 1
        tests += int(root.attrib.get("tests", 0))
        failures += int(root.attrib.get("failures", 0)) + int(root.attrib.get("errors", 0))
        skipped += int(root.attrib.get("skipped", 0))
    return suites, tests, failures, skipped


def verify_apk_signature(
    apksigner: Optional[Path],
    apk_path: Path,
    env: Dict[str, str],
) -> Dict[str, str]:
    if apksigner is None:
        print("[警告] 未在 Android SDK build-tools 或 PATH 中找到 apksigner，跳过验签。")
        return {"status": "SKIPPED", "detail": "apksigner unavailable"}

    cmd = [str(apksigner), "verify", "--verbose", "--print-certs", str(apk_path)]
    proc = subprocess.run(
        cmd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    out = proc.stdout or ""
    if proc.returncode != 0:
        raise RuntimeError(f"apksigner verify 失败（exit={proc.returncode}）：\n{out}")

    dn = ""
    sha256_cert = ""
    schemes: List[str] = []
    for line in out.splitlines():
        s = line.strip()
        if "Signer #1 certificate DN:" in s:
            dn = s.split(":", 1)[1].strip()
        elif "Signer #1 certificate SHA-256 digest:" in s:
            sha256_cert = s.split(":", 1)[1].strip()
        elif s.startswith("Verified using v") and s.endswith(": true"):
            scheme = s.replace("Verified using ", "").split("(", 1)[0].strip()
            schemes.append(scheme)

    is_debug = "Android Debug" in dn
    kind = "DEBUG 回退签名" if is_debug else "RELEASE 正式签名"
    return {
        "status": f"VERIFIED ({kind})",
        "dn": dn or "(unknown)",
        "cert_sha256": sha256_cert or "(unknown)",
        "schemes": ", ".join(schemes) if schemes else "verified",
        "apksigner": str(apksigner),
    }


def run_gradle(
    root: Path,
    android_dir: Path,
    tasks: List[str],
    env: Dict[str, str],
) -> Path:
    is_win = platform.system() == "Windows"
    wrapper = android_dir / ("gradlew.bat" if is_win else "gradlew")
    if not wrapper.is_file():
        raise FileNotFoundError(f"找不到 Gradle Wrapper：{wrapper}")
    if not is_win and not os.access(wrapper, os.X_OK):
        os.chmod(wrapper, os.stat(wrapper).st_mode | 0o111)

    log_dir = root / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_path = log_dir / "release-build.log"

    cmd = [str(wrapper), "-p", str(android_dir), *tasks]
    if is_win:
        cmd = ["cmd.exe", "/c", *cmd]

    print(f"构建中：{' '.join(tasks)}")
    with log_path.open("wb") as logf:
        proc = subprocess.run(cmd, cwd=str(root), env=env, stdout=logf, stderr=subprocess.STDOUT)

    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    tail = log_text.splitlines()[-20:]
    for line in tail:
        print(f"  {line}")

    if proc.returncode != 0:
        raise RuntimeError(f"Gradle 退出码 {proc.returncode}，完整日志：{log_path}")
    return log_path


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Plume-语笔 跨平台发版脚本")
    parser.add_argument("--version", help="目标版本号 X.Y.Z；不传则按当前版本直接出包")
    parser.add_argument("--no-bump", action="store_true", help="显式指定不升版本号，按当前版本构建")
    parser.add_argument("--code", type=int, default=0, help="手工指定 versionCode（默认旧值+1）")
    parser.add_argument("--notes", action="append", nargs="+", default=[], help="CHANGELOG 条目文本")
    parser.add_argument("--skip-tests", action="store_true", help="跳过 :app:testDebugUnitTest")
    parser.add_argument("--skip-build", action="store_true", help="只改版本号与文档，不运行 Gradle")
    parser.add_argument("--dry-run", action="store_true", help="只打印计划，不写入文件、不构建")
    args = parser.parse_args(argv)

    if args.version and args.no_bump:
        parser.error("--version 与 --no-bump 不能同时指定")

    root = Path(__file__).resolve().parent.parent
    android_dir = root / "android-app"
    build_gradle = android_dir / "app" / "build.gradle.kts"
    if not build_gradle.is_file():
        raise FileNotFoundError(f"找不到 {build_gradle}，请在仓库内运行本脚本")

    cur_version, cur_code = read_current_version(build_gradle)
    do_bump = bool(args.version) and not args.no_bump

    if do_bump:
        target_version = args.version.strip()
        if parse_semver(target_version) <= parse_semver(cur_version):
            raise ValueError(f"新版本 {target_version} 必须大于当前版本 {cur_version}")
        target_code = args.code if args.code > 0 else cur_code + 1
        if target_code <= cur_code:
            raise ValueError(f"versionCode 必须递增：当前 {cur_code}，收到 {target_code}")
    else:
        target_version = cur_version
        target_code = cur_code

    today = dt.date.today().isoformat()
    flat_notes = [item for group in args.notes for item in group]

    print("")
    print("=== Plume-语笔 发布计划 ===")
    if do_bump:
        print(f"  版本   {cur_version} (code {cur_code}) -> {target_version} (code {target_code})")
    else:
        print(f"  版本   {target_version} (code {target_code}) [no-bump]")
    print(f"  日期   {today}")
    print(f"  测试   {'跳过' if args.skip_tests else ':app:testDebugUnitTest'}")
    print(f"  构建   {'跳过' if args.skip_build else ':app:assembleRelease -> dist/'}")
    print("")

    if do_bump:
        patcher = FilePatcher(root)
        patcher.replace_pattern(
            "android-app/app/build.gradle.kts",
            r"versionCode\s*=\s*\d+",
            f"versionCode = {target_code}",
            "versionCode",
        )
        patcher.replace_pattern(
            "android-app/app/build.gradle.kts",
            r'versionName\s*=\s*"[^"]+"',
            f'versionName = "{target_version}"',
            "versionName",
        )
        patcher.replace_pattern(
            "android-app/AGENTS.md",
            r"`\d+\.\d+\.\d+`（versionCode \d+）",
            f"`{target_version}`（versionCode {target_code}）",
            "AGENTS.md 当前版本",
        )
        patcher.replace_pattern(
            "android-app/docs/AGENT_STATE.json",
            r'"versionName":\s*"[^"]+"',
            f'"versionName": "{target_version}"',
            "AGENT_STATE versionName",
        )
        patcher.replace_pattern(
            "android-app/docs/AGENT_STATE.json",
            r'"versionCode":\s*\d+',
            f'"versionCode": {target_code}',
            "AGENT_STATE versionCode",
        )
        patcher.replace_pattern(
            "scripts/make_handoff_zip.ps1",
            r'\[string\]\$Version = "\d+\.\d+\.\d+"',
            f'[string]$Version = "{target_version}"',
            "handoff 脚本默认版本",
        )
        patcher.insert_changelog("android-app/CHANGELOG.md", target_version, target_code, flat_notes, today)
        patcher.apply(dry_run=args.dry_run)

    if args.dry_run:
        print("\n演练结束（--dry-run），未写入文件或执行构建。")
        return 0

    if args.skip_build:
        print("\n已完成版本号与文档更新（--skip-build）。")
        return 0

    env = os.environ.copy()
    jdk21 = find_jdk21()
    if jdk21 is not None:
        env["JAVA_HOME"] = str(jdk21)
        env["PATH"] = f"{jdk21 / 'bin'}{os.pathsep}{env.get('PATH', '')}"

    sdk_dir = find_android_sdk(android_dir)
    if sdk_dir is not None:
        env.setdefault("ANDROID_HOME", str(sdk_dir))
        env.setdefault("ANDROID_SDK_ROOT", str(sdk_dir))

    tasks = [":app:assembleRelease"] if args.skip_tests else [":app:testDebugUnitTest", ":app:assembleRelease"]
    log_path = run_gradle(root, android_dir, tasks, env)

    apk_src = android_dir / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    if not apk_src.is_file():
        raise FileNotFoundError(f"构建完成但找不到 {apk_src}")

    dist_dir = root / "dist"
    dist_dir.mkdir(parents=True, exist_ok=True)
    apk_name = f"Yubi-arm64-v{target_version}.apk"
    dist_apk = dist_dir / apk_name
    shutil.copy2(apk_src, dist_apk)

    size_bytes = dist_apk.stat().st_size
    size_mb = round(size_bytes / (1024 * 1024), 1)
    sha256_hex = compute_sha256(dist_apk)
    sha256_path = dist_dir / f"Yubi-arm64-v{target_version}.sha256"
    sha256_path.write_text(f"{sha256_hex}  {apk_name}\n", encoding="utf-8")

    if do_bump:
        readme = root / "README.md"
        if readme.is_file():
            rd_text, rd_bom, _ = read_text_preserve(readme)
            if re.search(r"APK-[\d.]+%20MB", rd_text):
                rd_new = re.sub(r"APK-[\d.]+%20MB", f"APK-{size_mb}%20MB", rd_text)
                write_text_preserve(readme, rd_new, rd_bom)
                print(f"[改] {'README.md':<40} 徽章体积 -> {size_mb} MB")

    apksigner = find_apksigner(sdk_dir)
    sig_info = verify_apk_signature(apksigner, dist_apk, env)

    test_stats = None if args.skip_tests else summarize_unit_tests(android_dir)

    print("")
    print("=== 发布摘要 ===")
    print(f"  版本      : v{target_version} (versionCode {target_code})")
    if test_stats is not None:
        suites, tests, fails, skipped = test_stats
        print(f"  单元测试  : {suites} suites / {tests} cases / {fails} failed / {skipped} skipped")
    print(f"  APK 产物  : {dist_apk} ({size_mb} MB / {size_bytes} bytes)")
    print(f"  SHA-256   : {sha256_hex}")
    print(f"  校验文件  : {sha256_path}")
    print(f"  签名验证  : {sig_info['status']}")
    if "dn" in sig_info:
        print(f"  签名证书  : {sig_info['dn']} ({sig_info['schemes']})")
        print(f"  证书指纹  : {sig_info['cert_sha256']}")
    print(f"  构建日志  : {log_path}")
    print("")
    if do_bump:
        print("下一步（确认无误后手工执行）：")
        print("  git add -A")
        print(f'  git commit -m "release: v{target_version}"')
        print(f'  git tag -a v{target_version} -m "v{target_version}"')
        print("  git push origin main --tags")
        print("")
    print(f'装机验证：adb install -r "{dist_apk}"')
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"错误：{exc}", file=sys.stderr)
        raise SystemExit(1)

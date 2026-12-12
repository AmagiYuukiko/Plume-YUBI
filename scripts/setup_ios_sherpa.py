#!/usr/bin/env python3
"""
Fetch and install official sherpa-onnx iOS XCFramework into ios-app/Frameworks/.

Compatible with macOS system Python 3.9+.

Usage:
  python3 scripts/setup_ios_sherpa.py
  python3 scripts/setup_ios_sherpa.py --version 2.0.3 --dry-run
  python3 scripts/setup_ios_sherpa.py --self-test
"""
from __future__ import annotations

import argparse
import io
import os
import shutil
import sys
import tarfile
import tempfile
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

DEFAULT_SHERPA_VERSION = "2.0.3"
GITHUB_RELEASE_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
GHPROXY_PREFIX = "https://gh-proxy.com/"


def normalize_version(raw: str) -> str:
    cleaned = raw.strip()
    if cleaned.startswith("v") or cleaned.startswith("V"):
        cleaned = cleaned[1:]
    if not cleaned:
        raise ValueError("版本号不能为空")
    for ch in cleaned:
        if not (ch.isalnum() or ch in ".-_"):
            raise ValueError(f"非法版本号格式：{raw}")
    return cleaned


def archive_filename(version: str) -> str:
    ver = normalize_version(version)
    return f"sherpa-onnx-v{ver}-ios.tar.bz2"


def build_candidate_urls(
    version: str,
    custom_mirror: Optional[str] = None,
) -> List[Tuple[str, str]]:
    """Build ordered, deduplicated download candidates: custom -> GitHub -> gh-proxy."""
    ver = normalize_version(version)
    filename = archive_filename(ver)
    tag = f"v{ver}"
    github_url = f"{GITHUB_RELEASE_BASE}/{tag}/{filename}"
    ghproxy_url = f"{GHPROXY_PREFIX}{github_url}"

    ordered: Dict[str, Tuple[str, str]] = {}

    def add(name: str, url: str) -> None:
        key = url.lower()
        if key not in ordered:
            ordered[key] = (name, url)

    if custom_mirror and custom_mirror.strip():
        base = custom_mirror.strip()
        if not base.endswith("/"):
            base = base + "/"
        add("自定义镜像", f"{base}{filename}")

    add("GitHub 直连", github_url)
    add("gh-proxy 镜像", ghproxy_url)
    return list(ordered.values())


def validate_tar_member(member: tarfile.TarInfo, dest_root: Path) -> Path:
    """Reject path traversal, absolute paths, and unsafe symlinks/hardlinks."""
    name = member.name
    if not name or name.startswith("/") or name.startswith("\\"):
        raise ValueError(f"禁止绝对路径条目：{name}")
    parts = Path(name).parts
    if any(part == ".." for part in parts):
        raise ValueError(f"禁止目录穿越条目：{name}")
    if member.issym() or member.islnk():
        link_parts = Path(member.linkname).parts
        if member.linkname.startswith("/") or any(p == ".." for p in link_parts):
            raise ValueError(f"禁止不安全链接条目：{name} -> {member.linkname}")

    resolved_root = dest_root.resolve()
    resolved_target = (resolved_root / name).resolve()
    try:
        resolved_target.relative_to(resolved_root)
    except ValueError as exc:
        raise ValueError(f"压缩包条目越界：{name}") from exc
    return resolved_target


def safe_extract_tar_bz2(archive_path: Path, extract_dir: Path) -> None:
    """Verify every archive entry before extracting .tar.bz2."""
    extract_dir.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive_path, mode="r:bz2") as tf:
        members = tf.getmembers()
        if not members:
            raise ValueError(f"空压缩包：{archive_path}")
        for member in members:
            validate_tar_member(member, extract_dir)
        for member in members:
            tf.extract(member, path=extract_dir)


def validate_xcframework_dir(framework_dir: Path) -> None:
    """Ensure extracted directory looks like a valid XCFramework bundle."""
    if not framework_dir.is_dir():
        raise FileNotFoundError(f"目录不存在：{framework_dir}")
    info_plist = framework_dir / "Info.plist"
    if not info_plist.is_file() or info_plist.stat().st_size <= 0:
        raise ValueError(f"缺少有效的 Info.plist：{info_plist}")


def find_xcframeworks(root: Path) -> Dict[str, Path]:
    """Find sherpa-onnx.xcframework and optional onnxruntime.xcframework inside extracted tree."""
    found: Dict[str, Path] = {}
    targets = ("sherpa-onnx.xcframework", "onnxruntime.xcframework")
    for target in targets:
        matches = sorted(p for p in root.rglob(target) if p.is_dir())
        if matches:
            found[target] = matches[0]
    return found


def install_xcframeworks(
    archive_path: Path,
    dest_frameworks_dir: Path,
    force: bool = False,
) -> List[Path]:
    """Safely extract archive and place XCFrameworks into dest_frameworks_dir."""
    with tempfile.TemporaryDirectory(prefix="sherpa_ios_extract_") as tmp:
        tmp_path = Path(tmp)
        safe_extract_tar_bz2(archive_path, tmp_path)
        found = find_xcframeworks(tmp_path)
        if "sherpa-onnx.xcframework" not in found:
            raise FileNotFoundError("压缩包中未找到 sherpa-onnx.xcframework")

        dest_frameworks_dir.mkdir(parents=True, exist_ok=True)
        installed: List[Path] = []
        for name, src_dir in found.items():
            validate_xcframework_dir(src_dir)
            target_dir = dest_frameworks_dir / name
            if target_dir.exists():
                if not force:
                    raise FileExistsError(
                        f"目标已存在（加 --force 可覆盖）：{target_dir}"
                    )
                shutil.rmtree(target_dir)
            shutil.copytree(src_dir, target_dir, symlinks=True)
            validate_xcframework_dir(target_dir)
            installed.append(target_dir)
        return installed


def download_with_fallback(
    candidates: Sequence[Tuple[str, str]],
    out_file: Path,
    timeout_sec: int = 60,
) -> Tuple[str, str]:
    """Download archive from candidate URLs in order with .part cleanup on failure."""
    out_file.parent.mkdir(parents=True, exist_ok=True)
    part_file = out_file.with_suffix(out_file.suffix + ".part")
    errors: List[str] = []

    for name, url in candidates:
        print(f"[setup_ios_sherpa] 尝试从 {name} 下载：{url}")
        if part_file.exists():
            part_file.unlink()
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "PlumeYubi-iOS-Setup/1.0"},
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                if getattr(resp, "status", 200) >= 400:
                    raise RuntimeError(f"HTTP {resp.status}")
                with open(part_file, "wb") as f:
                    while True:
                        chunk = resp.read(256 * 1024)
                        if not chunk:
                            break
                        f.write(chunk)
            if part_file.stat().st_size <= 0:
                raise RuntimeError("下载文件为空")
            if out_file.exists():
                out_file.unlink()
            part_file.replace(out_file)
            return name, url
        except (urllib.error.URLError, OSError, RuntimeError) as exc:
            if part_file.exists():
                part_file.unlink()
            errors.append(f"{name}: {exc}")

    joined = "; ".join(errors) if errors else "无可用源"
    raise RuntimeError(f"所有下载源均失败：{joined}")


class SelfTests(unittest.TestCase):
    def test_version_and_urls(self) -> None:
        self.assertEqual(normalize_version("v2.0.3"), "2.0.3")
        self.assertEqual(normalize_version("2.0.3"), "2.0.3")
        self.assertEqual(archive_filename("v2.0.3"), "sherpa-onnx-v2.0.3-ios.tar.bz2")
        with self.assertRaises(ValueError):
            normalize_version("")
        with self.assertRaises(ValueError):
            normalize_version("2.0.3/../../etc")

        cands = build_candidate_urls("2.0.3")
        self.assertEqual(len(cands), 2)
        self.assertEqual(cands[0][0], "GitHub 直连")
        self.assertTrue(
            cands[0][1].endswith("/v2.0.3/sherpa-onnx-v2.0.3-ios.tar.bz2")
        )
        self.assertEqual(cands[1][0], "gh-proxy 镜像")
        self.assertTrue(cands[1][1].startswith(GHPROXY_PREFIX))

        gh_base = f"{GITHUB_RELEASE_BASE}/v2.0.3/"
        dedup = build_candidate_urls("2.0.3", custom_mirror=gh_base)
        self.assertEqual(len(dedup), 2)
        self.assertEqual(dedup[0][0], "自定义镜像")

    def test_tar_traversal_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bad_tar = root / "bad.tar.bz2"
            with tarfile.open(bad_tar, "w:bz2") as tf:
                payload = b"evil"
                info = tarfile.TarInfo("../escape.txt")
                info.size = len(payload)
                tf.addfile(info, io.BytesIO(payload))

            with self.assertRaises(ValueError):
                safe_extract_tar_bz2(bad_tar, root / "out")

    def test_valid_xcframework_install_and_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            good_tar = root / "sherpa-onnx-v2.0.3-ios.tar.bz2"
            with tarfile.open(good_tar, "w:bz2") as tf:
                for rel, data in [
                    ("build-ios/sherpa-onnx.xcframework/Info.plist", b"<plist/>"),
                    ("build-ios/sherpa-onnx.xcframework/ios-arm64/Headers/c-api.h", b"// h"),
                    ("build-ios/ios-onnxruntime/onnxruntime.xcframework/Info.plist", b"<plist/>"),
                ]:
                    info = tarfile.TarInfo(rel)
                    info.size = len(data)
                    tf.addfile(info, io.BytesIO(data))

            dest = root / "Frameworks"
            installed = install_xcframeworks(good_tar, dest, force=False)
            self.assertEqual(len(installed), 2)
            self.assertTrue((dest / "sherpa-onnx.xcframework" / "Info.plist").is_file())
            self.assertTrue((dest / "onnxruntime.xcframework" / "Info.plist").is_file())

            with self.assertRaises(FileExistsError):
                install_xcframeworks(good_tar, dest, force=False)

            installed_force = install_xcframeworks(good_tar, dest, force=True)
            self.assertEqual(len(installed_force), 2)

            bad_dir = root / "broken.xcframework"
            bad_dir.mkdir()
            with self.assertRaises(ValueError):
                validate_xcframework_dir(bad_dir)


def run_self_tests() -> int:
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(SelfTests)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    return 0 if result.wasSuccessful() else 1


def default_repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="下载并安装 sherpa-onnx iOS XCFramework 到 ios-app/Frameworks/"
    )
    parser.add_argument(
        "--version",
        default=DEFAULT_SHERPA_VERSION,
        help=f"sherpa-onnx 版本号（默认：{DEFAULT_SHERPA_VERSION}）",
    )
    parser.add_argument(
        "--mirror",
        default=None,
        help="可选自定义镜像根地址（包含 sherpa-onnx-v<ver>-ios.tar.bz2）",
    )
    parser.add_argument(
        "--dest",
        default=None,
        help="XCFramework 目标目录（默认：<repo>/ios-app/Frameworks）",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="若目标目录已存在 XCFramework，允许覆盖",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="仅打印将要下载的候选地址与目标路径，不发起网络请求",
    )
    parser.add_argument(
        "--self-test",
        action="store_true",
        help="运行离线自测（URL 构造、tar 安全校验、目录检查）",
    )
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.self_test:
        return run_self_tests()

    repo_root = default_repo_root()
    dest_dir = (
        Path(args.dest).expanduser().resolve()
        if args.dest
        else (repo_root / "ios-app" / "Frameworks")
    )
    candidates = build_candidate_urls(args.version, custom_mirror=args.mirror)
    target_bundle = dest_dir / "sherpa-onnx.xcframework"

    if args.dry_run:
        print(f"[dry-run] version: {normalize_version(args.version)}")
        print(f"[dry-run] archive: {archive_filename(args.version)}")
        print(f"[dry-run] dest:    {target_bundle}")
        for idx, (name, url) in enumerate(candidates, start=1):
            print(f"[dry-run] candidate {idx} ({name}): {url}")
        return 0

    if target_bundle.exists() and not args.force:
        validate_xcframework_dir(target_bundle)
        print(f"[setup_ios_sherpa] 已就绪（跳过下载，加 --force 可更新）：{target_bundle}")
        return 0

    with tempfile.TemporaryDirectory(prefix="sherpa_ios_dl_") as tmp:
        archive_path = Path(tmp) / archive_filename(args.version)
        mirror_name, used_url = download_with_fallback(candidates, archive_path)
        print(f"[setup_ios_sherpa] 下载完成（{mirror_name}）：{used_url}")
        installed = install_xcframeworks(archive_path, dest_dir, force=args.force)
        for path in installed:
            print(f"[setup_ios_sherpa] 已安装：{path}")

    return 0


if __name__ == "__main__":
    sys.exit(main())

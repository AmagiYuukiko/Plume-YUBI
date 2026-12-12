#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""`scripts/build_cn_release_pack.py` 的标准库单测。

运行：
    python3 -m unittest discover -s scripts -p "test_build_cn_release_pack.py" -v
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SCRIPT = REPO_ROOT / "scripts" / "build_cn_release_pack.py"
GUIDE_HTML = REPO_ROOT / "docs" / "cn-release" / "install_guide_mobile.html"
GUIDE_MD = REPO_ROOT / "docs" / "cn-release" / "INSTALL_GUIDE_CN.md"
SELLER_KIT = REPO_ROOT / "docs" / "cn-release" / "SELLER_KIT_CN.md"
DEVICE_PROFILER = (
    REPO_ROOT
    / "android-app/app/src/main/java/com/yg/frenchasr/core/DeviceProfiler.kt"
)

TIER_NAMES = {
    "A档_轻量省电包_6G以上手机适用.yubipack",
    "B档_均衡主力包_8G以上手机推荐.yubipack",
    "C档_旗舰精听包_12G以上旗舰专享.yubipack",
}
SINGLE_NAMES = {
    "单包_Canary轻量法欧语.yubipack",
    "单包_Zipformer中英流式.yubipack",
    "单包_Qwen3多语热词.yubipack",
    "单包_Whisper99语精修.yubipack",
    "单包_Cohere2B旗舰高精.yubipack",
    "单包_OPUS法中离线翻译.yubipack",
}
ALL_PACK_NAMES = TIER_NAMES | SINGLE_NAMES
NLLB_PACK_NAME = "单包_NLLB多语翻译_仅个人测试_禁止商用.yubipack"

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


def load_module():
    spec = importlib.util.spec_from_file_location("build_cn_release_pack", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    # dataclasses 在 from __future__ import annotations 下需要模块已注册
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


cnpack = load_module()


def run_cli(*args: str, timeout: int = 120) -> subprocess.CompletedProcess:
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONUTF8"] = "1"
    return subprocess.run(
        [sys.executable, str(SCRIPT), *map(str, args)],
        cwd=str(REPO_ROOT),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        env=env,
    )


def read_manifest(pack: Path) -> dict:
    with zipfile.ZipFile(pack, "r") as zf:
        return json.loads(zf.read("yubipack.json").decode("utf-8"))


def zip_names(pack: Path):
    with zipfile.ZipFile(pack, "r") as zf:
        return zf.namelist()


class PackBuildTestBase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="yubi-cn-test-")
        self.tmp = Path(self._tmp.name)
        self.models = self.tmp / "models"
        cnpack.create_demo_fixtures(self.models)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def build(self, out_dir: Path, *extra: str, models: Path | None = None):
        return run_cli(
            "--models-dir",
            str(models or self.models),
            "--out-dir",
            str(out_dir),
            "--created-at",
            "2026-12-12",
            *extra,
        )

    def pack_dir(self, out_dir: Path) -> Path:
        return out_dir / "2_离线模型包"


# ---------------------------------------------------------------------------
# 交付物 A：全流程与目录结构
# ---------------------------------------------------------------------------


class FullBuildTests(PackBuildTestBase):
    def test_demo_fixtures_full_flow_and_layout(self) -> None:
        out = self.tmp / "release"
        proc = run_cli(
            "--demo-fixtures",
            "--out-dir",
            str(out),
            "--created-at",
            "2026-12-12",
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("[演示]", proc.stdout)
        self.assertIn("完成", proc.stdout)

        packs = self.pack_dir(out)
        self.assertTrue(packs.is_dir())
        names = {p.name for p in packs.glob("*.yubipack")}
        self.assertEqual(names, ALL_PACK_NAMES)
        self.assertEqual(list(packs.glob("*.part")), [])

        self.assertTrue((out / "【先看我】手机安装与使用图文说明书.html").is_file())
        self.assertTrue((out / "THIRD_PARTY_LICENSES.txt").is_file())
        self.assertTrue((out / "网盘目录说明.txt").is_file())
        self.assertTrue((out / "SHA256SUMS.txt").is_file())
        self.assertTrue((out / "1_安装包").is_dir())

        # SHA256SUMS 覆盖所有交付文件，且哈希真实匹配
        sums = {}
        for line in (out / "SHA256SUMS.txt").read_text(encoding="utf-8").splitlines():
            digest, rel = line.split("  ", 1)
            sums[rel] = digest
        expected = {
            f.relative_to(out).as_posix()
            for f in out.rglob("*")
            if f.is_file() and f.name != "SHA256SUMS.txt"
        }
        self.assertEqual(set(sums), expected)
        for rel, digest in sums.items():
            actual = hashlib.sha256((out / rel).read_bytes()).hexdigest()
            self.assertEqual(actual, digest, rel)

        readme = (out / "网盘目录说明.txt").read_text(encoding="utf-8")
        for name in ALL_PACK_NAMES:
            self.assertIn(name, readme)
        self.assertIn("不要", readme)
        self.assertIn("arm64", readme)

    def test_single_packs_match_required_filenames(self) -> None:
        out = self.tmp / "release-single"
        proc = self.build(out, "--packs", "single-canary,single-opus")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        names = {p.name for p in self.pack_dir(out).glob("*.yubipack")}
        self.assertEqual(
            names,
            {"单包_Canary轻量法欧语.yubipack", "单包_OPUS法中离线翻译.yubipack"},
        )
        canary = read_manifest(self.pack_dir(out) / "单包_Canary轻量法欧语.yubipack")
        # C 极简档（4GB / 非 64 位）会推荐这个单包，门槛不能写成 6GB
        self.assertEqual(canary["minRamGb"], 4)
        self.assertEqual(canary["recommendedRamGb"], 4)

    def test_apk_copy_sha256_and_debug_warning(self) -> None:
        apk = self.tmp / "app-release.apk"
        with zipfile.ZipFile(apk, "w") as zf:
            zf.writestr("AndroidManifest.xml", b"fake")
            zf.writestr("META-INF/CERT.RSA", b"....CN=Android Debug,O=Android....")
        out = self.tmp / "release-apk"
        proc = self.build(out, "--apk", str(apk), "--packs", "single-canary")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        copied = out / "1_安装包" / "app-release.apk"
        self.assertTrue(copied.is_file())
        digest = hashlib.sha256(copied.read_bytes()).hexdigest()
        sha_file = out / "1_安装包" / "app-release.apk.sha256"
        self.assertEqual(sha_file.read_text(encoding="utf-8").split()[0], digest)
        self.assertIn("debug", proc.stdout.lower())
        self.assertIn("警告", proc.stdout)
        self.assertIn("app-release.apk", (out / "网盘目录说明.txt").read_text(encoding="utf-8"))

    def test_output_readme_and_licenses_no_risky_words(self) -> None:
        out = self.tmp / "release-words"
        proc = run_cli("--demo-fixtures", "--out-dir", str(out), "--created-at", "2026-12-12")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        licenses = (out / "THIRD_PARTY_LICENSES.txt").read_text(encoding="utf-8")
        for token in (
            "sherpa-onnx",
            "Apache-2.0",
            "ONNX Runtime",
            "MIT",
            "Silero VAD",
            "NVIDIA",
            "CC BY 4.0",
            "Helsinki-NLP",
            "Whisper",
            "Qwen3-ASR",
            "Cohere",
            "CC BY-NC 4.0",
        ):
            self.assertIn(token, licenses)
        self.assert_clean_wording(licenses)
        self.assert_clean_wording((out / "网盘目录说明.txt").read_text(encoding="utf-8"))

    def assert_clean_wording(self, text: str) -> None:
        banned = ["github", "翻墙", "科学上网", "google", "gemini", "vpn", "破解", "梯子", "huggingface"]
        low = text.lower()
        for word in banned:
            self.assertNotIn(word, low, f"出现风控敏感词：{word}")


# ---------------------------------------------------------------------------
# Schema / ZIP 格式
# ---------------------------------------------------------------------------


class SchemaTests(PackBuildTestBase):
    def test_manifest_schema_matches_distribution_plan(self) -> None:
        out = self.tmp / "release-schema"
        proc = self.build(out, "--packs", "tier-b")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        pack = self.pack_dir(out) / "B档_均衡主力包_8G以上手机推荐.yubipack"
        manifest = read_manifest(pack)

        self.assertEqual(set(manifest), MANIFEST_TOP_KEYS)
        self.assertEqual(manifest["formatVersion"], 1)
        self.assertEqual(manifest["packId"], "cn-tier-b-balanced")
        self.assertEqual(manifest["tier"], "B")
        self.assertEqual(manifest["minRamGb"], 8)
        self.assertEqual(manifest["recommendedRamGb"], 8)
        self.assertIs(manifest["commercialSafe"], True)
        self.assertRegex(manifest["createdAt"], r"^\d{4}-\d{2}-\d{2}$")
        self.assertTrue(manifest["packName"].startswith("B档"))
        self.assertTrue(manifest["description"])

        self.assertEqual([e["id"] for e in manifest["entries"]], ["qwen3-asr", "local-opus"])
        for entry in manifest["entries"]:
            self.assertEqual(set(entry), MANIFEST_ENTRY_KEYS)
            self.assertIn(entry["kind"], ("asr", "mt"))
            for key in ("unpackedMb", "ramMb", "fileCount"):
                self.assertIsInstance(entry[key], int)
                self.assertGreater(entry[key], 0)
        self.assertEqual(manifest["entries"][0]["rootDir"], "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25")
        self.assertEqual(manifest["entries"][1]["rootDir"], "onnx")
        self.assertEqual(manifest["entries"][1]["license"], "CC BY 4.0 (Helsinki-NLP)")

        self.assertTrue(manifest["checksums"])
        for name, digest in manifest["checksums"].items():
            self.assertRegex(name, r"^[^/].*")
            self.assertNotIn("..", name.split("/"))
            self.assertRegex(digest, r"^[0-9a-f]{64}$")

        names = set(zip_names(pack))
        for name, digest in manifest["checksums"].items():
            self.assertIn(name, names)
            with zipfile.ZipFile(pack) as zf:
                self.assertEqual(hashlib.sha256(zf.read(name)).hexdigest(), digest)

        errors = cnpack.validate_manifest(manifest)
        self.assertEqual(errors, [])

    def test_validate_manifest_rejects_broken_payloads(self) -> None:
        out = self.tmp / "release-validate"
        proc = self.build(out, "--packs", "single-canary")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        good = read_manifest(self.pack_dir(out) / "单包_Canary轻量法欧语.yubipack")
        self.assertEqual(cnpack.validate_manifest(good), [])

        cases = []
        m = json.loads(json.dumps(good))
        del m["packId"]
        cases.append((m, "缺少字段"))
        m = json.loads(json.dumps(good))
        m["formatVersion"] = 2
        cases.append((m, "formatVersion"))
        m = json.loads(json.dumps(good))
        m["commercialSafe"] = "true"
        cases.append((m, "布尔"))
        m = json.loads(json.dumps(good))
        first = next(iter(m["checksums"]))
        m["checksums"][first] = "deadbeef"
        cases.append((m, "SHA-256"))
        m = json.loads(json.dumps(good))
        m["checksums"]["onnx/nllb-600m/encoder.int8.onnx"] = "a" * 64
        cases.append((m, "NLLB"))
        m = json.loads(json.dumps(good))
        m["entries"][0]["fileCount"] = 0
        cases.append((m, "正整数"))
        m = json.loads(json.dumps(good))
        m["extraField"] = 1
        cases.append((m, "schema 之外"))

        for payload, needle in cases:
            errors = cnpack.validate_manifest(payload)
            self.assertTrue(errors, needle)
            self.assertTrue(any(needle in e for e in errors), f"{needle} / {errors}")

    def test_zip_stored_and_path_safety(self) -> None:
        out = self.tmp / "release-zip"
        proc = self.build(out)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        for pack in self.pack_dir(out).glob("*.yubipack"):
            with zipfile.ZipFile(pack) as zf:
                infos = zf.infolist()
                self.assertTrue(infos)
                for info in infos:
                    self.assertEqual(
                        info.compress_type,
                        zipfile.ZIP_STORED,
                        f"{pack.name}:{info.filename} 不是 ZIP_STORED",
                    )
                    name = info.filename
                    self.assertFalse(name.startswith("/"), name)
                    self.assertNotIn("\\", name)
                    self.assertNotIn("..", name.split("/"))
                    self.assertNotIn(".", name.split("/"))
                    self.assertNotIn(":", name)
                self.assertIn("yubipack.json", zf.namelist())

    def test_pack_ids_and_filenames_match_device_profiler(self) -> None:
        # 与 Android 端 DeviceProfiler 的推荐常量做契约校验，防止两边改名漂移。
        if not DEVICE_PROFILER.is_file():
            self.skipTest("DeviceProfiler.kt 尚未合入")
        text = DEVICE_PROFILER.read_text(encoding="utf-8")

        expected_ids = set(re.findall(r'packId\s*=\s*"([^"]+)"', text))
        self.assertTrue(expected_ids)
        ours = {p.pack_id for p in cnpack.PACKS} | {cnpack.NLLB_PACK.pack_id}
        self.assertTrue(
            expected_ids.issubset(ours),
            f"DeviceProfiler 推荐了脚本不存在的 packId: {expected_ids - ours}",
        )

        constants = dict(re.findall(r'const val (PACK_[A-Z_]+)\s*=\s*"([^"]+)"', text))
        expected_files = {
            "PACK_TIER_A": "A档_轻量省电包_6G以上手机适用.yubipack",
            "PACK_TIER_B": "B档_均衡主力包_8G以上手机推荐.yubipack",
            "PACK_TIER_C": "C档_旗舰精听包_12G以上旗舰专享.yubipack",
            "PACK_SINGLE_CANARY": "单包_Canary轻量法欧语.yubipack",
            "PACK_SINGLE_ZIPFORMER": "单包_Zipformer中英流式.yubipack",
        }
        for name, filename in expected_files.items():
            if name in constants:
                self.assertEqual(constants[name], filename, name)
                self.assertIn(filename, {p.filename for p in cnpack.PACKS})

    def test_demo_fixtures_refuses_to_overwrite_real_models(self) -> None:
        foreign = self.tmp / "real-models"
        foreign.mkdir()
        weight = foreign / "encoder.int8.onnx"
        weight.write_bytes(b"real-weight")
        with self.assertRaises(ValueError):
            cnpack.create_demo_fixtures(foreign)
        self.assertTrue(weight.is_file())
        self.assertEqual(weight.read_bytes(), b"real-weight")

    def test_checksums_cover_critical_model_files(self) -> None:
        out = self.tmp / "release-checksums"
        proc = self.build(out, "--packs", "tier-a")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        pack = self.pack_dir(out) / "A档_轻量省电包_6G以上手机适用.yubipack"
        manifest = read_manifest(pack)
        expected = {
            "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/encoder.int8.onnx",
            "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/decoder.int8.onnx",
            "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/tokens.txt",
            "sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/joiner-epoch-99-avg-1.int8.onnx",
            "onnx/opus-fr-en/encoder.int8.onnx",
            "onnx/opus-en-zh/spm_target.bin",
        }
        self.assertTrue(expected.issubset(set(manifest["checksums"])))


# ---------------------------------------------------------------------------
# 校验
# ---------------------------------------------------------------------------


class VerifyTests(PackBuildTestBase):
    def _built_pack(self) -> Path:
        out = self.tmp / "release-verify"
        proc = self.build(out, "--packs", "single-canary")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        return self.pack_dir(out) / "单包_Canary轻量法欧语.yubipack"

    def test_verify_passes_on_good_pack(self) -> None:
        pack = self._built_pack()
        proc = run_cli("--verify", str(pack))
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("通过", proc.stdout)
        self.assertIn("SHA-256", proc.stdout)
        self.assertIn("3/3", proc.stdout)

    def test_verify_detects_tampered_bytes(self) -> None:
        pack = self._built_pack()
        tampered = self.tmp / "tampered.yubipack"
        with zipfile.ZipFile(pack) as src, zipfile.ZipFile(
            tampered, "w", compression=zipfile.ZIP_STORED
        ) as dst:
            for info in src.infolist():
                data = src.read(info.filename)
                if info.filename.endswith("encoder.int8.onnx"):
                    data = data[:-1] + bytes([data[-1] ^ 0xFF])
                dst.writestr(info, data)
        proc = run_cli("--verify", str(tampered))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("SHA-256 不匹配", proc.stdout)
        self.assertIn("encoder.int8.onnx", proc.stdout)

    def test_verify_detects_corrupt_zip(self) -> None:
        pack = self._built_pack()
        broken = self.tmp / "broken.yubipack"
        raw = pack.read_bytes()
        broken.write_bytes(raw[: len(raw) // 2])
        proc = run_cli("--verify", str(broken))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("未通过", proc.stdout)

    def test_verify_rejects_zip_slip(self) -> None:
        malicious = self.tmp / "slip.yubipack"
        manifest = {
            "formatVersion": 1,
            "packId": "bad",
            "packName": "bad",
            "tier": "A",
            "minRamGb": 6,
            "recommendedRamGb": 6,
            "commercialSafe": True,
            "createdAt": "2026-12-12",
            "description": "bad",
            "entries": [
                {
                    "kind": "asr",
                    "id": "canary-180m",
                    "label": "x",
                    "rootDir": "../evil",
                    "unpackedMb": 1,
                    "ramMb": 1,
                    "license": "Apache-2.0",
                    "fileCount": 1,
                }
            ],
            "checksums": {"../evil/a.onnx": "a" * 64},
        }
        with zipfile.ZipFile(malicious, "w") as zf:
            zf.writestr("yubipack.json", json.dumps(manifest))
            zf.writestr("../evil/a.onnx", b"x")
        proc = run_cli("--verify", str(malicious))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("危险片段", proc.stdout)

    def test_verify_missing_file(self) -> None:
        proc = run_cli("--verify", str(self.tmp / "nope.yubipack"))
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("不存在", proc.stdout)


# ---------------------------------------------------------------------------
# 商用合规：NLLB
# ---------------------------------------------------------------------------


class NllbGuardTests(PackBuildTestBase):
    def setUp(self) -> None:
        super().setUp()
        cnpack.create_demo_fixtures(self.models, with_nllb=True)
        self.assertTrue((self.models / "onnx/nllb-600m/encoder.int8.onnx").is_file())

    def test_nllb_never_in_default_commercial_packs(self) -> None:
        out = self.tmp / "release-nllb-default"
        proc = self.build(out)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("合规拦截", proc.stdout)
        self.assertIn("CC BY-NC 4.0", proc.stdout)
        self.assertIn("不会打进", proc.stdout)

        packs = list(self.pack_dir(out).glob("*.yubipack"))
        self.assertEqual({p.name for p in packs}, ALL_PACK_NAMES)
        for pack in packs:
            names = zip_names(pack)
            for name in names:
                self.assertNotIn("nllb", name.lower(), f"{pack.name} 混入 {name}")
            manifest = read_manifest(pack)
            self.assertIs(manifest["commercialSafe"], True)
            for entry in manifest["entries"]:
                self.assertNotIn("nllb", entry["id"].lower())
                self.assertNotIn("nllb", entry["rootDir"].lower())

    def test_nllb_only_in_explicit_personal_pack(self) -> None:
        out = self.tmp / "release-nllb-allowed"
        proc = self.build(out, "--allow-non-commercial-nllb", "--packs", "tier-b")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("个人测试", proc.stdout)

        personal = self.pack_dir(out) / NLLB_PACK_NAME
        self.assertTrue(personal.is_file())
        manifest = read_manifest(personal)
        self.assertIs(manifest["commercialSafe"], False)
        self.assertEqual(manifest["tier"], "personal")
        self.assertTrue(any("nllb" in n for n in zip_names(personal)))
        self.assertTrue(any("nllb" in k for k in manifest["checksums"]))

        tier_b = self.pack_dir(out) / "B档_均衡主力包_8G以上手机推荐.yubipack"
        self.assertTrue(tier_b.is_file())
        self.assertIs(read_manifest(tier_b)["commercialSafe"], True)
        self.assertFalse(any("nllb" in n.lower() for n in zip_names(tier_b)))

        verify = run_cli("--verify", str(personal))
        self.assertEqual(verify.returncode, 0, verify.stdout + verify.stderr)
        self.assertIn("否", verify.stdout)


# ---------------------------------------------------------------------------
# 缺失模型：跳过 vs --strict
# ---------------------------------------------------------------------------


class MissingModelTests(PackBuildTestBase):
    def setUp(self) -> None:
        super().setUp()
        shutil.rmtree(self.models / "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25")

    def test_skip_missing_model_gracefully(self) -> None:
        out = self.tmp / "release-skip"
        proc = self.build(out, "--packs", "tier-b,single-canary")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("跳过", proc.stdout)
        self.assertIn("qwen3-asr", proc.stdout)
        self.assertIn("conv_frontend.onnx", proc.stdout)
        names = {p.name for p in self.pack_dir(out).glob("*.yubipack")}
        self.assertEqual(names, {"单包_Canary轻量法欧语.yubipack"})
        self.assertFalse((self.pack_dir(out) / "B档_均衡主力包_8G以上手机推荐.yubipack").exists())

    def test_strict_fails_and_writes_nothing(self) -> None:
        out = self.tmp / "release-strict"
        proc = self.build(out, "--packs", "tier-b", "--strict")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("--strict", proc.stdout + proc.stderr)
        self.assertIn("qwen3-asr", proc.stdout + proc.stderr)
        self.assertFalse((self.pack_dir(out) / "B档_均衡主力包_8G以上手机推荐.yubipack").exists())

    def test_partial_file_is_reported(self) -> None:
        (self.models / "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/tokens.txt").write_bytes(b"")
        out = self.tmp / "release-partial"
        proc = self.build(out, "--packs", "single-canary,single-opus")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("tokens.txt", proc.stdout)
        self.assertIn("跳过", proc.stdout)
        names = {p.name for p in self.pack_dir(out).glob("*.yubipack")}
        self.assertEqual(names, {"单包_OPUS法中离线翻译.yubipack"})


# ---------------------------------------------------------------------------
# 文档合规
# ---------------------------------------------------------------------------


class DocsComplianceTests(unittest.TestCase):
    BANNED = ["github", "翻墙", "科学上网", "google", "gemini", "vpn", "破解", "梯子", "huggingface"]

    def test_docs_exist(self) -> None:
        for path in (GUIDE_MD, GUIDE_HTML, SELLER_KIT):
            self.assertTrue(path.is_file(), f"缺少交付文档 {path}")
            self.assertGreater(path.stat().st_size, 500, path)

    def test_no_risky_words(self) -> None:
        for path in (GUIDE_MD, GUIDE_HTML, SELLER_KIT):
            text = path.read_text(encoding="utf-8").lower()
            for word in self.BANNED:
                self.assertNotIn(word, text, f"{path.name} 出现风控敏感词：{word}")

    def test_install_guide_covers_required_sections(self) -> None:
        md = GUIDE_MD.read_text(encoding="utf-8")
        html = GUIDE_HTML.read_text(encoding="utf-8")
        for token in (
            "30 秒",
            "本机性能体检",
            "允许安装未知来源",
            "纯净模式",
            "千万不要",
            "用其他应用打开",
            "夸克",
            "百度网盘",
            "WeiXin",
            "华为",
            "小米",
            "OPPO",
            "vivo",
            "荣耀",
            "内录",
            "热词",
            "SRT",
            "iPhone",
            "32 位",
            "CC BY 4.0",
            "Apache-2.0",
            "MIT",
        ):
            self.assertIn(token, md, f"INSTALL_GUIDE_CN.md 缺少内容：{token}")
        for token in ("viewport", "<style", "本机性能体检", "yubipack", "CC BY 4.0"):
            self.assertIn(token, html, f"HTML 缺少内容：{token}")
        self.assertNotRegex(html.lower(), r"(src|href)\s*=\s*[\"']https?://")
        self.assertNotIn("<script src", html.lower())
        self.assertNotIn("@import", html.lower())

    def test_seller_kit_covers_required_sections(self) -> None:
        text = SELLER_KIT.read_text(encoding="utf-8")
        for token in ("闲鱼", "淘宝", "SKU", "拍前必看", "自动发货", "话术", "64 位", "苹果"):
            self.assertIn(token, text, f"SELLER_KIT_CN.md 缺少：{token}")


if __name__ == "__main__":
    unittest.main(verbosity=2)

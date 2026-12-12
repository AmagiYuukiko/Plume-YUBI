#!/usr/bin/env python3
"""跨平台真机自动跑分（macOS / Linux / Windows，纯 Python 3.9+ 标准库）。

替代 ``scripts/phone_mt_autotest.ps1``：不再依赖 PowerShell，也不再写死
``D:\\Android\\Sdk\\platform-tools\\adb.exe``。工作原理和 App 内置的 autotest 开关一致：

  1. 写 ``shared_prefs/french_asr.xml``（``settings_json`` + ``onboarding_completed=true``），
     先 ``am force-stop``，再用 ``run-as`` 覆盖进 App 私有目录；
  2. 清空 ``files/autotest.txt``、``touch files/autotest.flag``；
  3. 冷启 ``com.yg.frenchasr/.MainActivity --ez autotest true``；
  4. 轮询 ``files/autotest.txt`` 直到 ``SOURCE_DONE`` 或超时；
  5. 解析 ``MODEL_READY`` / ``FINAL`` / ``MT_LOAD`` / ``TRANSLATION`` / ``SOURCE_DONE``，
     按 ``--max-rtf`` / ``--max-rss-mb`` / ``--require-translation`` 判门禁，
     可选截图与 JSON 报告，``finally`` 里清掉 ``autotest.flag``。

用法
----
    # 只跑 ASR 基线（canary-180m），不翻译
    python3 scripts/phone_autotest.py

    # 换模型 + 4 线程 + 端侧翻译门禁
    python3 scripts/phone_autotest.py --model cohere-2b --threads 4 \\
        --engine local-opus --max-rtf 0.8 --max-rss-mb 3800

    # 装包 + 双语 + 截图 + JSON 报告
    python3 scripts/phone_autotest.py --apk android-app/app/build/outputs/apk/debug/app-debug.apk \\
        --bilingual --screenshot logs/autotest.png --json-out logs/autotest-report.json

    # 不上设备，只跑内置自检（CI 用）
    python3 scripts/phone_autotest.py --self-test

退出码：0 = 通过；1 = 回归 / 超时 / 环境错误（adb 找不到、安装失败等）。
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from typing import Any, Dict, List, Optional, Sequence, Tuple

PACKAGE = "com.yg.frenchasr"
ACTIVITY = ".MainActivity"
PREFS_FILE = "french_asr.xml"
REMOTE_PREFS = "/data/local/tmp/french_asr.xml"
REMOTE_SCREENSHOT = "/sdcard/yubi_autotest.png"
ENGINES = ("none", "local-opus", "local-nllb")
THREAD_CHOICES = (1, 2, 4, 6, 8)
DEFAULT_MODEL = "canary-180m"


# ---------------------------------------------------------------------------
# adb 发现
# ---------------------------------------------------------------------------


def _exe(name: str) -> str:
    if os.name == "nt":
        return name + ".exe"
    return name


def adb_candidates(explicit: Optional[str] = None) -> List[str]:
    """按优先级列出候选 adb 路径（--adb > PATH > ANDROID_HOME > 常见安装位置）。"""
    out: List[str] = []
    if explicit:
        out.append(os.path.expanduser(explicit))
        return out

    found = shutil.which("adb")
    if found:
        out.append(found)

    for env_name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        base = os.environ.get(env_name, "").strip()
        if base:
            out.append(os.path.join(os.path.expanduser(base), "platform-tools", _exe("adb")))

    home = os.path.expanduser("~")
    out.extend([
        os.path.join(home, "Library", "Android", "sdk", "platform-tools", _exe("adb")),
        os.path.join(home, "Android", "Sdk", "platform-tools", _exe("adb")),
    ])
    local_appdata = os.environ.get("LOCALAPPDATA", "").strip()
    if local_appdata:
        out.append(os.path.join(local_appdata, "Android", "Sdk", "platform-tools", _exe("adb")))
    return out


def find_adb(explicit: Optional[str] = None) -> Optional[str]:
    for path in adb_candidates(explicit):
        if os.path.isfile(path) and (os.name == "nt" or os.access(path, os.X_OK)):
            return path
    return None


class AdbError(RuntimeError):
    pass


class Adb(object):
    """很薄的 adb 封装：合并 stdout/stderr（adb 把进度写 stderr）。"""

    def __init__(self, path: str, serial: Optional[str] = None, verbose: bool = False) -> None:
        self.path = path
        self.serial = serial
        self.verbose = verbose

    def _cmd(self, args: Sequence[str]) -> List[str]:
        cmd = [self.path]
        if self.serial:
            cmd.extend(["-s", self.serial])
        cmd.extend(args)
        return cmd

    def run(self, args: Sequence[str], timeout: float = 120.0) -> Tuple[int, str]:
        cmd = self._cmd(args)
        if self.verbose:
            print("  $ " + " ".join(cmd))
        try:
            proc = subprocess.run(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout,
            )
        except subprocess.TimeoutExpired:
            raise AdbError("adb 命令超时（%.0fs）：%s" % (timeout, " ".join(args)))
        except OSError as exc:
            raise AdbError("无法启动 adb：%s" % exc)
        return proc.returncode, (proc.stdout or "").replace("\r\n", "\n")

    def check(self, args: Sequence[str], timeout: float = 120.0) -> str:
        code, out = self.run(args, timeout=timeout)
        if code != 0:
            raise AdbError("adb %s 失败（退出码 %d）：%s"
                           % (" ".join(args[:2]), code, out.strip()[:400]))
        return out

    def shell(self, command: str, timeout: float = 60.0) -> str:
        return self.check(["shell", command], timeout=timeout)

    def try_shell(self, command: str, timeout: float = 60.0) -> Tuple[int, str]:
        """不看退出码的 shell；用于 wakeup / dismiss-keyguard / 轮询读日志。"""
        return self.run(["shell", command], timeout=timeout)

    def run_as(self, command: str, timeout: float = 60.0) -> str:
        return self.shell("run-as %s %s" % (PACKAGE, command), timeout=timeout)

    def try_run_as(self, command: str, timeout: float = 60.0) -> Tuple[int, str]:
        return self.run(["shell", "run-as %s %s" % (PACKAGE, command)], timeout=timeout)


def pick_device(adb: Adb) -> str:
    code, out = adb.run(["devices"], timeout=30)
    if code != 0:
        raise AdbError("adb devices 失败：%s" % out.strip())
    devices = []
    for line in out.splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices"):
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise AdbError("没有在线的 adb 设备。先 `adb devices` 看看；"
                       "若显示 unauthorized，请在手机上点“允许 USB 调试”。")
    return devices[0]


# ---------------------------------------------------------------------------
# SharedPreferences XML
# ---------------------------------------------------------------------------


def xml_escape(text: str) -> str:
    """XML 转义（& 必须第一个换，否则会二次转义）。"""
    return (text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace('"', "&quot;")
            .replace("'", "&apos;"))


def build_settings(model: str, threads: int, engine: str, bilingual: bool) -> Dict[str, Any]:
    """构造与 core/AsrSettings.kt 对齐的 settings_json 字典。"""
    translate = engine != "none"
    return {
        "modelId": model,
        "threads": threads,
        "rollingPreview": True,
        "previewIntervalMs": 500,
        "minPreviewSec": 0.6,
        "vadThreshold": 0.5,
        "vadMinSilence": 0.25,
        "vadMinSpeech": 0.25,
        "vadMaxSpeech": 20.0,
        "languageLock": True,
        "language": "fr",
        "prompt": "",
        "autoTranslate": translate,
        "targetLang": "zh",
        "geminiModel": "gemini-2.5-flash",
        "translateEngine": engine if translate else "gemini",
        "contextSentences": 4,
        "proxyUrl": "",
        "bilingualMode": bool(bilingual),
        "bilingualLangA": "zh",
        "bilingualLangB": "fr",
    }


def build_prefs_xml(settings: Dict[str, Any]) -> str:
    """生成 Android SharedPreferences XML（settings_json + onboarding_completed）。"""
    payload = json.dumps(settings, ensure_ascii=False, separators=(",", ":"))
    escaped = xml_escape(payload)
    lines = [
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>",
        "<map>",
        '    <string name="settings_json">%s</string>' % escaped,
        '    <boolean name="onboarding_completed" value="true" />',
        "</map>",
        "",
    ]
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# autotest.txt 解析
# ---------------------------------------------------------------------------

RE_MODEL_READY = re.compile(
    r"^MODEL_READY model=(?P<model>\S*) threads=(?P<threads>-?\d+)"
    r" loadMs=(?P<load>\d+) rssMB=(?P<rss>\d+)")
RE_BOOT = re.compile(r"^BOOT ready=(?P<ready>\S+) model=(?P<model>\S*) threads=(?P<threads>-?\d+)")
RE_FINAL = re.compile(
    r"^FINAL seg=(?P<seg>\S+) sec=(?P<sec>-?[0-9.]+) ms=(?P<ms>\d+)"
    r" rtf=(?P<rtf>-?[0-9.]+) rssMB=(?P<rss>\d+) text=(?P<text>.*)$")
RE_MT_LOAD = re.compile(r"^MT_LOAD (?P<engine>\S+) ok=(?P<ok>\S+) ms=(?P<ms>\d+) err=(?P<err>.*)$")
RE_TRANSLATION = re.compile(
    r"^TRANSLATION (?P<engine>\S+) ms=(?P<ms>\d+) src=(?P<src>.*?)"
    r" mid=(?P<mid>.*?) text=(?P<text>.*)$")
RE_TRANSLATION_FAILED = re.compile(r"^TRANSLATION (?P<engine>\S+) FAILED (?P<error>.*)$")
RE_SOURCE_DONE = re.compile(r"^SOURCE_DONE rssMB=(?P<rss>\d+)")


def _as_int(text: Optional[str]) -> Optional[int]:
    try:
        return int(text) if text is not None else None
    except (TypeError, ValueError):
        return None


def _as_float(text: Optional[str]) -> Optional[float]:
    try:
        return float(text) if text is not None else None
    except (TypeError, ValueError):
        return None


def parse_autotest_log(text: str) -> Dict[str, Any]:
    """把一个 autotest.txt 文本解析成指标字典（永不抛异常）。"""
    metrics: Dict[str, Any] = {
        "lineCount": 0,
        "boot": None,
        "modelReady": False,
        "model": None,
        "threads": None,
        "loadMs": None,
        "finalCount": 0,
        "segments": [],
        "avgRtf": None,
        "maxRtf": None,
        "overallRtf": None,
        "maxRssMb": None,
        "mtLoad": None,
        "mtLoadMs": None,
        "mtOk": None,
        "translations": 0,
        "failedTranslations": 0,
        "translationEngines": [],
        "translationErrors": [],
        "sourceDone": False,
        "text": "",
        "transcript": "",
    }
    if not text:
        return metrics

    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    metrics["lineCount"] = len([ln for ln in lines if ln.strip()])
    segments: List[Dict[str, Any]] = []
    texts: List[str] = []
    rtf_values: List[float] = []
    rss_values: List[int] = []
    engines: List[str] = []
    errors: List[str] = []
    total_ms = 0
    total_sec = 0.0

    for raw in lines:
        line = raw.rstrip()
        if not line:
            continue

        match = RE_BOOT.match(line)
        if match:
            metrics["boot"] = {
                "ready": match.group("ready"),
                "model": match.group("model"),
                "threads": _as_int(match.group("threads")),
            }
            continue

        match = RE_MODEL_READY.match(line)
        if match:
            metrics["modelReady"] = True
            metrics["model"] = match.group("model") or None
            metrics["threads"] = _as_int(match.group("threads"))
            metrics["loadMs"] = _as_int(match.group("load"))
            rss = _as_int(match.group("rss"))
            if rss is not None:
                rss_values.append(rss)
            continue

        match = RE_FINAL.match(line)
        if match:
            rtf = _as_float(match.group("rtf"))
            ms = _as_int(match.group("ms"))
            sec = _as_float(match.group("sec"))
            rss = _as_int(match.group("rss"))
            segment = {
                "range": match.group("seg"),
                "sec": sec,
                "ms": ms,
                "rtf": rtf,
                "rssMb": rss,
                "text": match.group("text"),
            }
            segments.append(segment)
            if match.group("text"):
                texts.append(match.group("text"))
            if rtf is not None:
                rtf_values.append(rtf)
            if rss is not None:
                rss_values.append(rss)
            if ms is not None:
                total_ms += ms
            if sec is not None:
                total_sec += max(sec, 0.0)
            continue

        match = RE_MT_LOAD.match(line)
        if match:
            ok_text = match.group("ok").strip().lower()
            error = match.group("err").strip()
            metrics["mtLoad"] = {
                "engine": match.group("engine"),
                "ok": ok_text in ("true", "1", "yes"),
                "ms": _as_int(match.group("ms")),
                "error": None if error in ("null", "", "none") else error,
            }
            metrics["mtLoadMs"] = _as_int(match.group("ms"))
            metrics["mtOk"] = ok_text in ("true", "1", "yes")
            continue

        match = RE_TRANSLATION_FAILED.match(line)
        if match:
            metrics["failedTranslations"] += 1
            errors.append(match.group("error").strip())
            engines.append(match.group("engine"))
            continue

        match = RE_TRANSLATION.match(line)
        if match:
            metrics["translations"] += 1
            engines.append(match.group("engine"))
            continue

        match = RE_SOURCE_DONE.match(line)
        if match:
            metrics["sourceDone"] = True
            rss = _as_int(match.group("rss"))
            if rss is not None:
                rss_values.append(rss)
            continue

    metrics["segments"] = segments
    metrics["finalCount"] = len(segments)
    if rtf_values:
        metrics["avgRtf"] = round(sum(rtf_values) / len(rtf_values), 4)
        metrics["maxRtf"] = round(max(rtf_values), 4)
    if total_sec > 0:
        metrics["overallRtf"] = round(total_ms / 1000.0 / total_sec, 4)
    if rss_values:
        metrics["maxRssMb"] = max(rss_values)
    metrics["translationEngines"] = sorted(set(engines))
    metrics["translationErrors"] = errors
    metrics["text"] = "\n".join(texts)
    metrics["transcript"] = " ".join(texts)
    return metrics


# ---------------------------------------------------------------------------
# 门禁
# ---------------------------------------------------------------------------


def evaluate_gates(metrics: Dict[str, Any], config: Dict[str, Any]) -> List[Dict[str, Any]]:
    """返回逐项门禁结果；全部 ok 才算通过。"""
    gates: List[Dict[str, Any]] = []

    def add(name: str, ok: bool, detail: str, value: Any = None, limit: Any = None) -> None:
        gates.append({"name": name, "ok": bool(ok), "detail": detail,
                      "value": value, "limit": limit})

    add("autotest_log", metrics["lineCount"] > 0,
        "读到 %d 行 autotest.txt" % metrics["lineCount"], metrics["lineCount"])
    add("source_done", metrics["sourceDone"],
        "音频跑完" if metrics["sourceDone"] else "没等到 SOURCE_DONE（超时或 App 崩溃）")
    add("final_segments", metrics["finalCount"] > 0,
        "定稿 %d 段" % metrics["finalCount"], metrics["finalCount"])

    max_rtf = config.get("maxRtf")
    if max_rtf is not None:
        avg = metrics["avgRtf"]
        worst = metrics["maxRtf"]
        if avg is None or worst is None:
            add("max_rtf", False, "日志里没有 FINAL rtf，无法判断", None, max_rtf)
        else:
            ok = avg <= max_rtf and worst <= max_rtf
            add("max_rtf", ok,
                "avg=%.3f max=%.3f 阈值 %.3f" % (avg, worst, max_rtf),
                {"avg": avg, "max": worst}, max_rtf)

    max_rss = config.get("maxRssMb")
    if max_rss is not None:
        peak = metrics["maxRssMb"]
        if peak is None:
            add("max_rss_mb", False, "日志里没有 rssMB，无法判断", None, max_rss)
        else:
            add("max_rss_mb", peak <= max_rss,
                "峰值 %d MB，阈值 %d MB" % (peak, max_rss), peak, max_rss)

    if config.get("requireTranslation"):
        ok = metrics["translations"] > 0 and metrics["failedTranslations"] == 0
        add("translation", ok,
            "成功 %d 条，失败 %d 条"
            % (metrics["translations"], metrics["failedTranslations"]),
            {"ok": metrics["translations"],
             "failed": metrics["failedTranslations"]})

    if config.get("engine", "none") != "none":
        if metrics["mtLoad"] is None:
            add("mt_load", False, "日志里没有 MT_LOAD，本地翻译模型没加载")
        else:
            add("mt_load", bool(metrics["mtOk"]),
                "%s ok=%s ms=%s"
                % (metrics["mtLoad"]["engine"], metrics["mtOk"], metrics["mtLoadMs"]),
                metrics["mtLoad"], True)

    return gates


def gates_passed(gates: Sequence[Dict[str, Any]]) -> bool:
    return all(item["ok"] for item in gates)


# ---------------------------------------------------------------------------
# 真机流程
# ---------------------------------------------------------------------------


def _now() -> str:
    return dt.datetime.now().astimezone().isoformat(timespec="seconds")


def optional_float(text: Optional[str]) -> Optional[float]:
    """允许 CI 把 --max-rtf 传成空串 / none（等价于不设门禁）。"""
    if text is None:
        return None
    text = text.strip()
    if text in ("", "-", "none", "None", "null"):
        return None
    return float(text)


def optional_int(text: Optional[str]) -> Optional[int]:
    if text is None:
        return None
    text = text.strip()
    if text in ("", "-", "none", "None", "null"):
        return None
    return int(text)


def _snap_threads(value: int) -> int:
    if value in THREAD_CHOICES:
        return value
    best = min(THREAD_CHOICES, key=lambda item: abs(item - value))
    print("提示：线程数 %d 不在 %s 里，AsrSettings.sanitized() 会吸附成 %d"
          % (value, list(THREAD_CHOICES), best))
    return best


def _write_text(path: str, text: str) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def _device_info(adb: Adb) -> Dict[str, Any]:
    info: Dict[str, Any] = {"serial": adb.serial}
    for prop, key in (("ro.product.model", "model"),
                      ("ro.product.device", "device"),
                      ("ro.build.version.release", "android"),
                      ("ro.build.version.sdk", "sdk")):
        try:
            code, out = adb.run(["shell", "getprop " + prop], timeout=20)
            if code == 0:
                info[key] = out.strip() or None
        except AdbError:
            info[key] = None
    return info


def run_device_test(args: argparse.Namespace, adb: Adb) -> int:
    started = time.time()
    started_at = _now()
    config = {
        "package": PACKAGE,
        "model": args.model,
        "engine": args.engine,
        "threads": args.threads,
        "bilingual": bool(args.bilingual),
        "timeoutSec": args.timeout,
        "maxRtf": args.max_rtf,
        "maxRssMb": args.max_rss_mb,
        "requireTranslation": bool(args.require_translation),
        "apk": os.path.abspath(args.apk) if args.apk else None,
        "serial": args.serial,
    }

    device = {}
    settings = build_settings(args.model, args.threads, args.engine, args.bilingual)
    xml_text = build_prefs_xml(settings)
    tmpdir = tempfile.mkdtemp(prefix="yubi_autotest_")
    xml_local = os.path.join(tmpdir, PREFS_FILE)

    log_text = ""
    metrics: Dict[str, Any] = parse_autotest_log("")
    gates: List[Dict[str, Any]] = []
    exit_code = 1

    try:
        device = _device_info(adb)
        print("设备：%s（Android %s / SDK %s）"
              % (device.get("model") or device.get("serial") or "?",
                 device.get("android") or "?", device.get("sdk") or "?"))

        if args.apk:
            apk_path = os.path.abspath(args.apk)
            print("安装 APK：%s" % apk_path)
            code, out = adb.run(["install", "-r", apk_path], timeout=300)
            if code != 0 or "Success" not in out:
                raise AdbError("adb install 失败：%s" % out.strip()[:400])
            print("  安装成功")

        with open(xml_local, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(xml_text)

        print("写入配置：model=%s threads=%d engine=%s bilingual=%s"
              % (args.model, args.threads, args.engine, bool(args.bilingual)))
        adb.try_shell("am force-stop %s" % PACKAGE)
        time.sleep(1.0)
        adb.check(["push", xml_local, REMOTE_PREFS], timeout=60)
        adb.run_as("mkdir -p shared_prefs files")
        adb.run_as("cp %s shared_prefs/%s" % (REMOTE_PREFS, PREFS_FILE))
        adb.run_as("rm -f files/autotest.txt")
        adb.run_as("touch files/autotest.flag")

        adb.try_shell("input keyevent KEYCODE_WAKEUP")
        adb.try_shell("wm dismiss-keyguard")
        adb.shell("am start -n %s/%s --ez autotest true" % (PACKAGE, ACTIVITY))
        print("已冷启，等待 SOURCE_DONE（最多 %d s）..." % args.timeout)

        deadline = time.time() + args.timeout
        next_notice = time.time() + 15
        prev_log = ""
        while time.time() < deadline:
            time.sleep(3.0)
            # 文件可能还没创建 / 正在写入，读失败不能当成测试失败
            _code, current = adb.try_run_as("cat files/autotest.txt")
            if current.startswith(prev_log):
                new_lines = current[len(prev_log):].split("\n")
            else:
                new_lines = current.replace("\r\n", "\n").split("\n")
            prev_log = current
            log_text = current
            for line in new_lines:
                if line.startswith(("FINAL ", "MT_LOAD ", "TRANSLATION ", "SOURCE_DONE ")):
                    print("  · " + line[:160])
            if "SOURCE_DONE" in log_text:
                break
            if time.time() >= next_notice:
                partial = parse_autotest_log(log_text)
                print("  [%3ds] FINAL=%d rssMB=%s"
                      % (int(time.time() - started), partial["finalCount"],
                         partial["maxRssMb"]))
                next_notice = time.time() + 15

        metrics = parse_autotest_log(log_text)
        gates = evaluate_gates(metrics, config)
        exit_code = 0 if gates_passed(gates) else 1
    except AdbError as exc:
        print("错误：%s" % exc, file=sys.stderr)
        exit_code = 1
    finally:
        # 无论成败都要摘掉 flag，否则下次开 App 又会自动跑
        try:
            adb.try_shell("run-as %s rm -f files/autotest.flag" % PACKAGE, timeout=30)
            adb.try_shell("rm -f %s" % REMOTE_PREFS, timeout=30)
        except AdbError as exc:
            print("警告：清理 autotest.flag 失败：%s" % exc, file=sys.stderr)
        shutil.rmtree(tmpdir, ignore_errors=True)

    if args.screenshot and device:
        try:
            adb.try_shell("screencap -p %s" % REMOTE_SCREENSHOT, timeout=60)
            parent = os.path.dirname(os.path.abspath(args.screenshot))
            if parent:
                os.makedirs(parent, exist_ok=True)
            adb.check(["pull", REMOTE_SCREENSHOT, os.path.abspath(args.screenshot)], timeout=60)
            adb.try_shell("rm -f %s" % REMOTE_SCREENSHOT, timeout=30)
            print("截图：%s" % os.path.abspath(args.screenshot))
        except AdbError as exc:
            print("警告：截图失败：%s" % exc, file=sys.stderr)

    finished_at = _now()
    duration = round(time.time() - started, 2)
    report = {
        "schemaVersion": 1,
        "tool": "scripts/phone_autotest.py",
        "startedAt": started_at,
        "finishedAt": finished_at,
        "durationSec": duration,
        "passed": gates_passed(gates) if gates else False,
        "exitCode": exit_code,
        "config": config,
        "device": device,
        "metrics": metrics,
        "gates": gates,
        "rawLogTail": log_text.replace("\r\n", "\n").split("\n")[-200:],
    }

    print("")
    if not log_text.strip() and not gates:
        print("== 没有拿到 autotest.txt（见上方错误）==")
    print("== autotest.txt 摘要 ==")
    print("  MODEL_READY : model=%s threads=%s loadMs=%s"
          % (metrics["model"], metrics["threads"], metrics["loadMs"]))
    print("  FINAL       : %d 段  avgRtf=%s maxRtf=%s overallRtf=%s"
          % (metrics["finalCount"], metrics["avgRtf"], metrics["maxRtf"],
             metrics["overallRtf"]))
    print("  RSS 峰值    : %s MB" % metrics["maxRssMb"])
    if metrics["mtLoad"] is not None:
        print("  MT_LOAD     : %s ok=%s ms=%s err=%s"
              % (metrics["mtLoad"]["engine"], metrics["mtLoad"]["ok"],
                 metrics["mtLoadMs"], metrics["mtLoad"]["error"]))
    print("  TRANSLATION : %d 成功 / %d 失败"
          % (metrics["translations"], metrics["failedTranslations"]))
    print("  SOURCE_DONE : %s" % ("yes" if metrics["sourceDone"] else "NO"))
    if metrics["transcript"]:
        print("  转写        : %s" % metrics["transcript"][:200])

    if gates:
        print("")
        print("== 回归门禁 ==")
        for gate in gates:
            print("  [%s] %-14s %s"
                  % ("PASS" if gate["ok"] else "FAIL", gate["name"], gate["detail"]))
        print("")
        print("结论：%s（exit %d，%.1fs）"
              % ("PASS" if report["passed"] else "FAIL", exit_code, duration))
    if log_text.strip():
        print("")
        print("== 原始日志（尾 40 行）==")
        for line in log_text.replace("\r\n", "\n").split("\n")[-40:]:
            print(line)

    if args.json_out:
        out_path = os.path.abspath(args.json_out)
        try:
            _write_text(out_path, json.dumps(report, ensure_ascii=False, indent=2) + "\n")
            print("JSON 报告：%s" % out_path)
        except OSError as exc:
            print("警告：写 JSON 报告失败：%s" % exc, file=sys.stderr)

    return exit_code


# ---------------------------------------------------------------------------
# 自检
# ---------------------------------------------------------------------------


SAMPLE_LOG = "\n".join([
    "BOOT ready=true model=canary-180m threads=4",
    "MODEL_READY model=canary-180m threads=4 loadMs=1234 rssMB=800",
    "FINAL seg=0.00-3.20 sec=3.20 ms=900 rtf=0.281 rssMB=900 text=Bonjour tout le monde",
    "FINAL seg=3.20-6.00 sec=2.80 ms=1200 rtf=0.429 rssMB=1200 text=Comment allez-vous ?",
    "FINAL seg=6.00-9.00 sec=3.00 ms=1500 rtf=0.500 rssMB=1320 text=Je m'appelle 语笔",
    "MT_LOAD local-opus ok=true ms=812 err=null",
    "TRANSLATION local-opus ms=120 src=Bonjour mid=Hello text=你好",
    "TRANSLATION local-opus ms=130 src=Comment mid=How text=你好吗",
    "TRANSLATION local-opus FAILED timeout",
    "TRANSLATION local-opus ms=140 src=Je mid=I text=我叫语笔",
    "SOURCE_DONE rssMB=1400",
    "",
])

SAMPLE_LOG_OK = "\n".join([
    "MODEL_READY model=canary-180m threads=4 loadMs=1000 rssMB=700",
    "FINAL seg=0.00-2.00 sec=2.00 ms=400 rtf=0.200 rssMB=800 text=Bonjour",
    "FINAL seg=2.00-4.00 sec=2.00 ms=600 rtf=0.300 rssMB=900 text=Merci",
    "MT_LOAD local-nllb ok=true ms=500 err=null",
    "TRANSLATION local-nllb ms=90 src=Bonjour mid=- text=你好",
    "SOURCE_DONE rssMB=950",
    "",
])


def run_self_test() -> int:
    # 1) XML 生成与转义 ------------------------------------------------
    settings = build_settings("cohere-2b", 4, "local-opus", False)
    settings["prompt"] = "a<b>&\"c'd"
    xml_text = build_prefs_xml(settings)
    assert "&amp;" in xml_text and "&lt;" in xml_text and "&gt;" in xml_text
    assert "&quot;" in xml_text and "&apos;" in xml_text
    root = ET.fromstring(xml_text)
    assert root.tag == "map", root.tag
    str_node = root.find("string[@name='settings_json']")
    assert str_node is not None and str_node.text
    assert root.find("boolean[@name='onboarding_completed']").get("value") == "true"
    decoded = json.loads(str_node.text)
    assert decoded["modelId"] == "cohere-2b"
    assert decoded["prompt"] == "a<b>&\"c'd", decoded["prompt"]
    assert decoded["autoTranslate"] is True
    assert decoded["translateEngine"] == "local-opus"
    assert decoded["bilingualMode"] is False

    disabled = build_settings("whisper-turbo", 2, "none", False)
    assert disabled["autoTranslate"] is False
    assert disabled["translateEngine"] == "gemini"
    bilingual = build_settings("qwen3-asr", 6, "none", True)
    assert bilingual["bilingualMode"] is True
    assert (bilingual["bilingualLangA"], bilingual["bilingualLangB"]) == ("zh", "fr")
    assert "onboarding_completed" in xml_text

    # 2) 日志解析 ------------------------------------------------------
    metrics = parse_autotest_log(SAMPLE_LOG)
    assert metrics["modelReady"] is True
    assert metrics["model"] == "canary-180m"
    assert metrics["threads"] == 4
    assert metrics["loadMs"] == 1234
    assert metrics["finalCount"] == 3
    assert [seg["range"] for seg in metrics["segments"]] == [
        "0.00-3.20", "3.20-6.00", "6.00-9.00"]
    assert metrics["segments"][1]["sec"] == 2.8
    assert metrics["segments"][1]["ms"] == 1200
    assert abs(metrics["avgRtf"] - 0.4033) < 1e-3, metrics["avgRtf"]
    assert metrics["maxRtf"] == 0.5
    assert abs(metrics["overallRtf"] - 0.4) < 1e-3, metrics["overallRtf"]
    assert metrics["maxRssMb"] == 1400
    assert metrics["mtLoad"]["engine"] == "local-opus"
    assert metrics["mtLoad"]["ok"] is True
    assert metrics["mtLoadMs"] == 812
    assert metrics["translations"] == 3
    assert metrics["failedTranslations"] == 1
    assert metrics["translationErrors"] == ["timeout"]
    assert metrics["sourceDone"] is True
    assert "语笔" in metrics["text"]
    assert metrics["transcript"].startswith("Bonjour tout le monde")

    empty = parse_autotest_log("")
    assert empty["finalCount"] == 0 and empty["avgRtf"] is None
    garbage = parse_autotest_log("not a log line\nFINAL seg=x\n")
    assert garbage["finalCount"] == 0

    # 3) 门禁判定 ------------------------------------------------------
    ok_metrics = parse_autotest_log(SAMPLE_LOG_OK)
    pass_cfg = {"engine": "local-nllb", "requireTranslation": True,
                "maxRtf": 0.35, "maxRssMb": 1000}
    gates = evaluate_gates(ok_metrics, pass_cfg)
    assert gates_passed(gates), [(g["name"], g["detail"]) for g in gates if not g["ok"]]

    rtf_fail = evaluate_gates(ok_metrics, {"engine": "none", "maxRtf": 0.25,
                                           "maxRssMb": None, "requireTranslation": False})
    assert not gates_passed(rtf_fail)
    assert any(g["name"] == "max_rtf" and not g["ok"] for g in rtf_fail)

    rss_fail = evaluate_gates(ok_metrics, {"engine": "none", "maxRtf": None,
                                           "maxRssMb": 800, "requireTranslation": False})
    assert not gates_passed(rss_fail)
    assert any(g["name"] == "max_rss_mb" and not g["ok"] for g in rss_fail)

    timeout_metrics = parse_autotest_log("MODEL_READY model=x threads=4 loadMs=1 rssMB=1\n")
    timeout_gates = evaluate_gates(timeout_metrics, {"engine": "none"})
    assert not gates_passed(timeout_gates)
    assert any(g["name"] == "source_done" and not g["ok"] for g in timeout_gates)

    no_tx_metrics = parse_autotest_log(
        "MODEL_READY model=x threads=4 loadMs=1 rssMB=1\n"
        "FINAL seg=0.00-2.00 sec=2.00 ms=400 rtf=0.200 rssMB=10 text=Bonjour\n"
        "SOURCE_DONE rssMB=100\n")
    no_tx = evaluate_gates(no_tx_metrics, {"engine": "none", "requireTranslation": True})
    assert not gates_passed(no_tx)
    assert any(g["name"] == "translation" and not g["ok"] for g in no_tx)

    failed_tx_metrics = parse_autotest_log(SAMPLE_LOG)
    failed_tx = evaluate_gates(failed_tx_metrics, {"engine": "local-opus",
                                                   "requireTranslation": True})
    assert not gates_passed(failed_tx)
    assert any(g["name"] == "translation" and not g["ok"] for g in failed_tx)
    assert all(g["ok"] for g in failed_tx if g["name"] == "mt_load")

    bad_mt = parse_autotest_log("MT_LOAD local-opus ok=false ms=0 err=missing\nSOURCE_DONE rssMB=1\n")
    bad_mt_gates = evaluate_gates(bad_mt, {"engine": "local-opus"})
    assert any(g["name"] == "mt_load" and not g["ok"] for g in bad_mt_gates)

    # 4) adb 候选路径（不要求机器上真的装了 adb） -----------------------
    candidates = adb_candidates("/tmp/whatever/adb")
    assert candidates[0].endswith("adb")
    assert len(adb_candidates()) >= 1

    print("[SELF-TEST] XML 转义/生成、settings_json 往返、onboarding_completed 均通过")
    print("[SELF-TEST] 日志解析：MODEL_READY / 3 段 FINAL / MT_LOAD / 3+1 TRANSLATION / SOURCE_DONE 均通过")
    print("[SELF-TEST] 门禁：RTF、RSS、超时、缺翻译、翻译失败、MT_LOAD=false 六类判定均通过")
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="跨平台真机 autotest：写配置 -> 冷启 -> 解析 autotest.txt -> 回归门禁")
    parser.add_argument("--adb", help="adb 可执行文件路径（默认自动发现）")
    parser.add_argument("--model", default=DEFAULT_MODEL,
                        help="模型 id，如 cohere-2b / qwen3-asr / whisper-turbo / "
                             "canary-180m / zipformer-stream（默认 %s）" % DEFAULT_MODEL)
    parser.add_argument("--engine", default="none", choices=ENGINES,
                        help="翻译引擎（默认 none；local-opus / local-nllb 会自动开自动翻译）")
    parser.add_argument("--threads", type=int, default=4, help="识别线程数（默认 4）")
    parser.add_argument("--bilingual", action="store_true",
                        help="开启双语双向模式（bilingualMode=true，zh/fr）")
    parser.add_argument("--apk", help="可选：先 adb install -r 这个 APK")
    parser.add_argument("--serial", help="可选：adb -s 指定的设备序列号")
    parser.add_argument("--timeout", type=int, default=180, help="等待 SOURCE_DONE 的秒数（默认 180）")
    parser.add_argument("--max-rtf", type=optional_float,
                        help="RTF 回归门禁（mean 与 max 都不得超过；空串/none 表示不设）")
    parser.add_argument("--max-rss-mb", type=optional_int,
                        help="内存回归门禁（RSS 峰值 MB；空串/none 表示不设）")
    parser.add_argument("--require-translation", action="store_true",
                        help="要求至少一条翻译且无失败（--engine != none 时自动开启）")
    parser.add_argument("--screenshot", help="可选：把真机截图保存到该 PNG 路径")
    parser.add_argument("--json-out", help="可选：把摘要写成 JSON")
    parser.add_argument("--self-test", action="store_true", help="跑内置单元自检后退出")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    if args.timeout <= 0:
        parser.error("--timeout 必须大于 0")
    if args.threads <= 0:
        parser.error("--threads 必须大于 0")
    if args.max_rtf is not None and args.max_rtf <= 0:
        parser.error("--max-rtf 必须大于 0")
    if args.max_rss_mb is not None and args.max_rss_mb <= 0:
        parser.error("--max-rss-mb 必须大于 0")
    if args.apk and not os.path.isfile(args.apk):
        parser.error("--apk 不存在：%s" % args.apk)

    args.threads = _snap_threads(args.threads)
    if args.engine != "none":
        args.require_translation = True

    adb_path = find_adb(args.adb)
    if not adb_path:
        print("错误：找不到 adb。请用 --adb 指定，或把 platform-tools 加进 PATH，"
              "或设置 ANDROID_HOME / ANDROID_SDK_ROOT。", file=sys.stderr)
        tried = "\n".join("  - " + item for item in adb_candidates(args.adb))
        print("已尝试：\n" + tried, file=sys.stderr)
        return 1
    print("adb：%s" % adb_path)

    adb = Adb(adb_path, serial=args.serial)
    try:
        if args.serial is None:
            args.serial = pick_device(adb)
            adb.serial = args.serial
            print("设备序列号：%s" % args.serial)
        else:
            code, state = adb.run(["get-state"], timeout=20)
            if code != 0 or "device" not in state:
                print("错误：--serial %s 不可用：%s"
                      % (args.serial, state.strip() or "unknown"), file=sys.stderr)
                return 1
            print("设备序列号：%s（--serial）" % args.serial)
    except AdbError as exc:
        print("错误：%s" % exc, file=sys.stderr)
        return 1

    return run_device_test(args, adb)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\n已中断", file=sys.stderr)
        sys.exit(1)

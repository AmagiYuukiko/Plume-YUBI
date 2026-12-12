# CI 与真机自动跑分（phone_autotest.py）

本文覆盖两件事：

1. `.github/workflows/android-ci.yml` 里的两条 CI 链路：托管机上的「自检 + 单测 + 构建」，
   以及自托管真机上的「装包 + autotest + 回归门禁」。
2. `scripts/phone_autotest.py` 怎么在本机（macOS / Linux / Windows）跑，怎么读结果、
   怎么设阈值、怎么接一台自己的 Android 设备当 runner。

> 设备端 autotest 的实现一直在 App 里：`MainActivity` 检查 intent extra `autotest` 或
> `files/autotest.flag`，命中后自动跑「内置法语示例」，把过程写进 `files/autotest.txt`。
> 本文的脚本只负责「写配置 → 冷启 → 读日志 → 判门禁」，不修改 App 代码。

---

## 1. CI 总览

| Job | Runner | 触发条件 | 干什么 |
|---|---|---|---|
| `android-check` | `ubuntu-latest`（GitHub 托管） | `push` / `pull_request` 到 `main`，以及手动 dispatch | 跑 3 个 Python 脚本的 `--self-test`、`:app:testDebugUnitTest`、`:app:assembleDebug`，上传 JUnit 报告与 `app-debug.apk` |
| `device-regression` | `[self-hosted, android-device]`（自己的机器 + 真机） | 仅 `workflow_dispatch` 且勾选 `run_device_regression` | 构建 Debug APK，`adb install -r` 后用 `phone_autotest.py` 跑真实模型，上传 JSON 报告与截图 |

`device-regression` 依赖 `android-check`，所以只有单测和构建都过了才会碰真机；
`push` / PR 不会触发它，避免没有 runner 时任务长期排队。

### 1.1 手动触发真机回归

GitHub → **Actions** → **Android CI** → **Run workflow**，填写：

| 输入 | 默认 | 说明 |
|---|---|---|
| `run_device_regression` | `false` | 勾上才会跑真机 Job |
| `model` | `canary-180m` | 任意模型 id：`canary-180m` / `qwen3-asr` / `whisper-turbo` / `cohere-2b` 等 |
| `engine` | `none` | `none` / `local-opus` / `local-nllb`；非 `none` 时脚本自动加 `--require-translation` |
| `max_rtf` | `0.6` | RTF 上限（mean 与 max 都不得超过）；留空表示不设门禁 |

真机 Job 实际执行的命令（见 workflow 的 `真机 autotest` step）：

```bash
mkdir -p logs
python3 scripts/phone_autotest.py \
  --apk android-app/app/build/outputs/apk/debug/app-debug.apk \
  --model "canary-180m" \
  --engine "none" \
  --max-rtf "0.6" \
  --json-out logs/autotest-report.json \
  --screenshot logs/autotest.png
```

退出码 `0` 表示通过；`1` 表示回归失败、超时或环境错误（adb 找不到、安装失败等）。
失败时 Job 变红，但 `logs/autotest-report.json` 与 `logs/autotest.png` 仍会以
`device-autotest` artifact 上传（`if: always()`）。

### 1.2 托管机 Job 的产物

| artifact | 内容 |
|---|---|
| `junit-report` | `android-app/app/build/test-results/testDebugUnitTest/**/*.xml` 与 HTML 报告 |
| `app-debug-apk` | `android-app/app/build/outputs/apk/debug/app-debug.apk` |
| `device-autotest` | `logs/autotest-report.json`、`logs/autotest.png` |

---

## 2. 本机跑 `scripts/phone_autotest.py`

脚本是纯标准库（`argparse` / `subprocess` / `json` / `xml.etree` / `zipfile` 都不用），
不需要 `pip install`，Python **3.9+** 即可。

### 2.1 前置条件

1. `adb devices` 能看到一台状态为 `device` 的手机（`unauthorized` 就在手机上点「允许 USB 调试」）。
2. 手机里装的是 **debug 包**（`run-as com.yg.frenchasr` 只对 debuggable 包有效）。
3. 被测模型已经推到手机上。换模型前先跑：
   `scripts/push_models_to_phone.ps1`（Windows）或按 `android-app/docs/DATA_LAYOUT.md` 手工放到
   `/sdcard/Android/data/com.yg.frenchasr/files/models/<模型 id>/`。
4. 屏幕解锁、不要有弹窗；脚本会 `KEYCODE_WAKEUP` + `wm dismiss-keyguard`，但锁屏密码它解不了。

### 2.2 adb 自动发现顺序

`--adb <path>` 优先级最高；否则依次尝试：

1. `PATH` 里的 `adb`（`shutil.which`）
2. `$ANDROID_HOME/platform-tools/adb`
3. `$ANDROID_SDK_ROOT/platform-tools/adb`
4. `~/Library/Android/sdk/platform-tools/adb`（macOS Android Studio 默认）
5. `~/Android/Sdk/platform-tools/adb`（Linux 常见）
6. `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`（Windows）

都找不到会打印「已尝试」列表并以 `1` 退出。

### 2.3 macOS / Linux

```bash
# 基线：canary-180m，4 线程，不翻译，只要求 SOURCE_DONE 且有定稿
python3 scripts/phone_autotest.py

# 换模型
python3 scripts/phone_autotest.py --model cohere-2b --threads 4

# 端侧翻译 + 门禁（local-* 会自动 --require-translation）
python3 scripts/phone_autotest.py \
  --model cohere-2b --engine local-opus \
  --max-rtf 0.9 --max-rss-mb 3800

# 先装包再跑，留截图和 JSON
python3 scripts/phone_autotest.py \
  --apk android-app/app/build/outputs/apk/debug/app-debug.apk \
  --model canary-180m \
  --screenshot logs/autotest.png \
  --json-out logs/autotest-report.json

# 多设备时指定序列号（adb devices 第一列）
python3 scripts/phone_autotest.py --serial 1234567890abcdef --model whisper-turbo

# 双语双向模式（bilingualMode=true, zh <-> fr）
python3 scripts/phone_autotest.py --model qwen3-asr --bilingual

# adb 不在 PATH / SDK 默认位置
python3 scripts/phone_autotest.py --adb "$HOME/Android/Sdk/platform-tools/adb"
```

### 2.4 Windows（PowerShell / cmd）

```powershell
# 把 platform-tools 加进当前会话的 PATH（只影响这个窗口）
$env:Path += ";D:\Android\Sdk\platform-tools"

python scripts\phone_autotest.py --model canary-180m --threads 4

python scripts\phone_autotest.py `
  --apk android-app\app\build\outputs\apk\debug\app-debug.apk `
  --engine local-nllb `
  --max-rtf 1.2 --max-rss-mb 6000 `
  --screenshot logs\autotest.png `
  --json-out logs\autotest-report.json

# 或者完全绕过 PATH
python scripts\phone_autotest.py --adb "D:\Android\Sdk\platform-tools\adb.exe"
```

> Windows 下如果 `adb` 报 `%TEMP%\adb.log` 权限错误，先把
> `$env:TMP` / `$env:TEMP` 指到一个可写目录，再 `adb start-server`。

### 2.5 参数表

| 参数 | 默认 | 说明 |
|---|---|---|
| `--adb PATH` | 自动发现 | adb 可执行文件 |
| `--model ID` | `canary-180m` | 任意模型 id；App 端 `AsrSettings.sanitized()` 会把不认识的 id 回落到 `cohere-2b` |
| `--engine {none,local-opus,local-nllb}` | `none` | 非 `none` 时写 `autoTranslate=true` 并自动开启 `--require-translation` |
| `--threads N` | `4` | 只接受 1/2/4/6/8；其它值会吸附到最近的一档并提示 |
| `--bilingual` | 关 | `bilingualMode=true`，`bilingualLangA=zh`、`bilingualLangB=fr` |
| `--apk PATH` | 无 | 先 `adb install -r`；失败直接退出 1 |
| `--serial S` | 无 | `adb -s S`；不给就取 `adb devices` 里第一台 `device` |
| `--timeout N` | `180` | 等 `SOURCE_DONE` 的秒数；每 3 秒轮询一次 |
| `--max-rtf X` | 无 | RTF 门禁：`avgRtf` 和 `maxRtf` 都 ≤ X 才通过；空串 / `none` 视为不设 |
| `--max-rss-mb N` | 无 | RSS 峰值门禁；空串 / `none` 视为不设 |
| `--require-translation` | 关 | 要求「至少 1 条成功翻译且 0 条失败」；`--engine != none` 时自动为真 |
| `--screenshot PATH` | 无 | 跑完 `screencap` 并 `adb pull` 到该路径 |
| `--json-out PATH` | 无 | 写 JSON 摘要（含 config / device / metrics / gates / 原始日志尾部） |
| `--self-test` | — | 不上设备，跑内置单元自检（CI 用），通过退出 0 |

---

## 3. 脚本到底做了什么

1. **写配置**：生成 `shared_prefs/french_asr.xml`，内容是一段 XML 转义后的
   `settings_json`，外加 `<boolean name="onboarding_completed" value="true" />`。
   后者很关键——不写的话首启引导会弹出来挡住 autotest。
2. **停机换配置**：`am force-stop com.yg.frenchasr` → `adb push` 到 `/data/local/tmp/french_asr.xml`
   → `run-as ... cp` 覆盖 `shared_prefs/french_asr.xml` → 清空 `files/autotest.txt`
   → `run-as ... touch files/autotest.flag`。
   **顺序不能反**：如果先写文件再 force-stop，App 退出时会把内存里的旧设置写回去。
3. **冷启**：`KEYCODE_WAKEUP` + `wm dismiss-keyguard` +
   `am start -n com.yg.frenchasr/.MainActivity --ez autotest true`。
4. **轮询**：每 3 秒 `run-as ... cat files/autotest.txt`，读到 `SOURCE_DONE` 或超时为止。
   文件还没创建时读失败是正常现象，脚本会继续等。
5. **解析 + 判门禁**（见下一节），可选截图 / JSON。
6. **收尾**：`finally` 里删掉 `files/autotest.flag` 和 `/data/local/tmp/french_asr.xml`，
   避免下次开 App 又自动跑。

### 3.1 日志行与指标

| 日志行 | 提取的指标 |
|---|---|
| `MODEL_READY model=… threads=… loadMs=… rssMB=…` | `loadMs`、`model`、`threads`、RSS |
| `FINAL seg=a-b sec=… ms=… rtf=… rssMB=… text=…` | `finalCount`、`avgRtf`（算术平均）、`maxRtf`、`overallRtf`（总 ms / 总音频秒）、`maxRssMb`、`text` |
| `MT_LOAD <engine> ok=true/false ms=… err=…` | `mtLoad`、`mtLoadMs`、`mtOk` |
| `TRANSLATION <engine> ms=… src=… mid=… text=…` | `translations` +1 |
| `TRANSLATION <engine> FAILED <err>` | `failedTranslations` +1、`translationErrors` |
| `SOURCE_DONE rssMB=…` | `sourceDone=true`、RSS |

### 3.2 门禁（gate）与退出码

| gate | 何时出现 | 通过条件 |
|---|---|---|
| `autotest_log` | 总是 | 至少读到 1 行非空日志 |
| `source_done` | 总是 | 日志里出现 `SOURCE_DONE` |
| `final_segments` | 总是 | `FINAL` 段数 > 0 |
| `max_rtf` | 传了 `--max-rtf` | `avgRtf <= X` 且 `maxRtf <= X`；没有 rtf 数据也算失败 |
| `max_rss_mb` | 传了 `--max-rss-mb` | RSS 峰值 ≤ N；没有 rss 数据也算失败 |
| `translation` | `--require-translation` 或 `--engine != none` | 成功 ≥ 1 且失败 = 0 |
| `mt_load` | `--engine != none` | 有 `MT_LOAD` 且 `ok=true` |

所有 gate 都通过 → 退出 `0`；任一失败 → 退出 `1`。

### 3.3 Java 侧没有 `final` 的常见原因

| 现象 | 原因 | 处理 |
|---|---|---|
| 一直停在 `MODEL_READY` 之后 | 模型没推全 / 路径不对 | 重新 `push_models_to_phone`，看 `logcat` 有没有 `sherpa-onnx: Load ... failed` |
| 完全没有 `autotest.txt` | `run-as` 失败（release 包 / 未开 USB 调试） | 确认装的是 debug APK，`adb shell run-as com.yg.frenchasr ls` 能列目录 |
| 只有 `BOOT` 没有 `MODEL_READY` | 模型未安装，`engine.ready=false` | 先安装模型；`MODEL_READY` 只在加载完成后写 |
| `SOURCE_DONE` 有了但 `TRANSLATION` 为 0 | 本地翻译模型没推 / 引擎没选中 | 先跑 `push_models_to_phone.ps1 -LocalEngines`，再把 `--engine` 传对 |

---

## 4. 阈值门禁的用法

门禁的意义是「这次真机结果不能比基线差」。先量一遍基线，再把数字写进命令/CI 输入。

```bash
# 1) 先量基线（不设门禁，只看数字）
python3 scripts/phone_autotest.py --model canary-180m --json-out logs/baseline.json

# 2) 看 JSON 里的 metrics.avgRtf / maxRtf / maxRssMb / loadMs
python3 -c "import json;d=json.load(open('logs/baseline.json'));print(d['metrics'])"

# 3) 按基线留 10%~20% 余量设门禁
python3 scripts/phone_autotest.py \
  --model canary-180m \
  --max-rtf 0.6 --max-rss-mb 2200

# 4) 端侧翻译单独一套门禁（local-opus 比 ASR 慢，阈值要放宽）
python3 scripts/phone_autotest.py \
  --model canary-180m --engine local-opus \
  --max-rtf 0.9 --max-rss-mb 3000
```

参考量级（OnePlus PKX110 / Snapdragon 8 Elite / 4 线程 / 14.4 s 示例音频，
见 `android-app/docs/TESTING.md`）：Canary 180M 的 RTF 大约 0.2–0.3，Cohere 2B 更低但
RSS 到 3.5 GB；Whisper Turbo 约 0.9–1.2。阈值不要照抄，按自己的设备和模型实测再定。

JSON 报告结构（节选）：

```json
{
  "schemaVersion": 1,
  "tool": "scripts/phone_autotest.py",
  "startedAt": "2026-01-01T12:00:00+08:00",
  "durationSec": 52.3,
  "passed": true,
  "exitCode": 0,
  "config": { "model": "canary-180m", "engine": "none", "threads": 4, "maxRtf": 0.6 },
  "device": { "serial": "…", "model": "PKX110", "android": "16", "sdk": "36" },
  "metrics": {
    "model": "canary-180m", "loadMs": 812, "finalCount": 4,
    "avgRtf": 0.251, "maxRtf": 0.301, "maxRssMb": 1870,
    "mtLoad": null, "translations": 0, "failedTranslations": 0,
    "sourceDone": true, "text": "…", "transcript": "…"
  },
  "gates": [
    { "name": "source_done", "ok": true, "detail": "音频跑完" },
    { "name": "max_rtf", "ok": true, "detail": "avg=0.251 max=0.301 阈值 0.600" }
  ],
  "rawLogTail": ["MODEL_READY …", "FINAL …", "SOURCE_DONE …"]
}
```

---

## 5. 接一台自托管 Android runner

真机 Job 的 `runs-on: [self-hosted, android-device]`，所以 runner 必须同时带
`self-hosted` 和 `android-device` 两个 label。

### 5.1 机器准备（macOS / Linux / Windows 都一样）

1. 装 **JDK 21**（workflow 里的 `setup-java` 会准备工具链，但某些自托管环境仍建议本机有 JDK）。
2. 装 **Python 3.11**（`actions/setup-python@v5` 会装；没有网络代理问题时也可用系统 Python 3.9+）。
3. 装 **Android SDK platform-tools**，保证 `adb` 在 PATH，或设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`。
4. 接上手机，`adb devices` 显示 `device`；打开「开发者选项 → USB 调试」，授权这台电脑。
5. 关掉锁屏密码/保持唤醒（开发者选项里的「不锁定屏幕」），关掉动画：
   ```bash
   adb shell settings put global window_animation_scale 0
   adb shell settings put global transition_animation_scale 0
   adb shell settings put global animator_duration_scale 0
   ```
6. **模型权重提前推好**（CI 不下载 GB 级模型）：
   `scripts/push_models_to_phone.ps1` 或按 `android-app/docs/DATA_LAYOUT.md` 手工放。

Linux 还要加 udev 规则，避免每次插拔都要 root：

```bash
# /etc/udev/rules.d/51-android.rules
SUBSYSTEM=="usb", ATTR{idVendor}=="<厂商 VID>", MODE="0666", GROUP="plugdev"
sudo udevadm control --reload-rules && sudo udevadm trigger
```

### 5.2 注册 runner

GitHub 仓库 → **Settings → Actions → Runners → New self-hosted runner**，按页面给的命令：

**macOS / Linux**

```bash
mkdir actions-runner && cd actions-runner
curl -o actions-runner.tar.gz -L <页面给的 URL>
tar xzf actions-runner.tar.gz
./config.sh --url https://github.com/<owner>/<repo> --token <TOKEN> \
  --labels self-hosted,android-device --name android-device-01
./run.sh          # 前台试跑；确认能接任务后改成服务
sudo ./svc.sh install && sudo ./svc.sh start
```

**Windows（管理员 PowerShell）**

```powershell
mkdir actions-runner; cd actions-runner
Invoke-WebRequest -Uri <页面给的 URL> -OutFile actions-runner.zip
Expand-Archive -Path actions-runner.zip -DestinationPath .
.\config.cmd --url https://github.com/<owner>/<repo> --token <TOKEN> `
  --labels self-hosted,android-device --name android-device-01
.\run.cmd
# 确认可用后：
.\svc.cmd install
.\svc.cmd start
```

> 一台 runner 只接一台手机最稳。多台手机就注册多个 runner，都打上 `android-device`，
> 并在脚本里用 `--serial` 固定设备（需要给每个 runner 传不同参数时，建议拆成多个 job
> 或在仓库变量里存 serial）。

### 5.3 runner 上的注意事项

- **不要让 runner 以 root 跑 adb server**：`adb devices` 在 root 下能看到设备，但
  `adb install` 生成的文件属主会变，后续 `run-as` 可能异常。普通用户 + udev 规则更稳。
- runner 是常驻进程，手机可能休眠/掉线。建议在 job 前加一步健康检查（可选）：
  ```yaml
  - name: adb 健康检查
    run: adb devices && adb shell getprop ro.product.model
  ```
- 如果手机上装的是 **release 包**，`run-as` 会报 `package not debuggable`；CI 用的是
  `assembleDebug` 产物，别手动换成 release APK。
- 真机 Job 会跑 `assembleDebug`，runner 首次构建要下 Gradle 依赖；建议给 runner 配
  `~/.gradle` 缓存或长期在线，避免每次冷启动。

---

## 6. 本地复现 CI 的三条自检

```bash
python3 scripts/export_tokenizer_bin.py --self-test
python3 scripts/phone_autotest.py --self-test
python3 scripts/audit_ort_so.py --self-test
```

三条都退出 0，基本就能过 `android-check` 的 Python 部分。Gradle 部分等价于：

```bash
cd android-app
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
```

---

## 7. 常见问题

| 现象 | 处理 |
|---|---|
| `找不到 adb` | `--adb` 指定绝对路径；或 `export ANDROID_HOME=...`；Windows 检查 `adb.exe` 是否在 PATH |
| `没有在线的 adb 设备` | `adb kill-server && adb start-server`；换数据线/口；手机上重新授权 |
| `adb install` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 先 `adb uninstall com.yg.frenchasr`（会清数据/模型，谨慎） |
| 轮询一直空 | 确认 debug 包、`run-as` 可用、App 真的启动了（`adb shell pidof com.yg.frenchasr`） |
| `SOURCE_DONE` 后没有 `FINAL` | 模型/语言不匹配，或示例音频没被识别；看 `adb logcat -s ASR` 的 `AUTOTEST` 行 |
| 截图失败 | 部分 ROM 限制 `screencap` 到 `/sdcard`；脚本只警告不判失败，可换 `--screenshot` 路径重试 |
| 门禁 `max_rtf` 偶发失败 | 先看 `metrics.avgRtf/maxRtf`；手机发热/降频会让 RTF 抖动，阈值留 20% 余量 |

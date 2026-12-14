# 交付报告：iOS / Python 仓库加固（第 1 批 + 第 2 批）

- **任务**：`dsh-workspace/tasks/2026-12-14_ios-python-repo-hardening/brief.md`
- **执行方**：DSH (DeepSeek Harness)
- **日期**：2026-12-14
- **边界确认**：未修改 `android-app/` 下任何文件；所有改动均在 brief 白名单内。

## 一、第 1 批（3.1 iOS 工程加固）修改清单

1. **`ios-app/Sources/PlumeEngine/AudioCaptureManager.swift`**
   - 引入 `CaptureState`（`idle` / `starting(token)` / `running`）与单调 `startToken`，在 `NSLock` 内原子检查并置位启动状态，避免 `startCapture()` 并发重入竞态；启动失败或取消时通过 `defer` 回滚状态、注销观察者并停用 `AVAudioSession`。
   - 新增 `AudioCaptureEvent`（`interrupted` / `interruptionEnded(shouldResume:)` / `routeChanged` / `mediaServicesReset`）与 `setEventHandler`，在 `#if os(iOS)` 下注册 `AVAudioSession` 的 interruption / routeChange / mediaServicesWereReset 通知，停止采集时注销观察者；macOS 下通过条件编译保持可编译。
   - `stopCapture()` 支持取消正在启动的流程；`isCapturing` 仅在 `running` 状态返回 `true`。
2. **`ios-app/Sources/PlumeEngine/SessionController.swift`**
   - 引入单调递增的 `modelGeneration` / `diarizerGeneration`，模型切换与卸载任务执行前后校验 generation，避免快速切模型时旧卸载任务误卸新加载的模型。
   - 说话人切换触发的异步 flush 改为 `speakerFlushTask` 句柄串行串联（等待前一个任务后再执行），停止录音时先等待 pending flush，避免并发 flush。
   - 接入 `AudioCaptureEvent`：中断 / 媒体服务重置时保存当前内容并结束录音；中断结束与路由变化更新状态提示。
3. **`ios-app/Sources/PlumeEngine/SherpaBridge.swift`**
   - 检查 `SherpaOnnxCreateOnlineStream(rec)` 返回值，为 `nil` 时立即销毁刚创建的 recognizer 并抛出 `SherpaEngineError.modelLoadFailed`。
4. **`ios-app/PrivacyInfo.xcprivacy`（新建）**
   - 标准 Apple 隐私清单：`NSPrivacyTracking=false`、空追踪域名、无收集数据类型、声明 `NSPrivacyAccessedAPICategoryUserDefaults` 原因 `CA92.1`。
   - **集成提醒**：App target 需配置 `NSMicrophoneUsageDescription`（并打包本隐私清单）。

## 二、第 2 批（3.2 + 3.3）修改清单

### 3.2 Python 桌面工作台安全与文档
5. **`scripts/serve.py`**
   - 默认绑定保持 `127.0.0.1`；新增 `--host` / `YUBI_WEB_HOST` 与 `YUBI_WEB_PORT`/可选位置端口参数，自动探测可用端口时按目标 host 绑定验证。
   - 绑定非回环地址（如 `0.0.0.0`）时强制要求设置 `YUBI_WEB_TOKEN`，缺失则 `SystemExit` 拒绝启动；设置后导出 `YUBI_WEB_HOST` / `YUBI_WEB_TOKEN` 给应用。
   - `uvicorn` 延迟导入，使非回环拒绝逻辑无需安装运行依赖即可生效。
6. **`app/main.py`**
   - 顶部 docstring 更新为“Plume 语笔桌面工作台”，准确描述 Cohere / Whisper / Qwen3-ASR / Canary 等多模型 + Silero VAD 的定位与安全说明。
   - 新增回环判断、`YUBI_WEB_TOKEN` 读取、`Authorization: Bearer <token>` / `X-Yubi-Token` 提取及恒定时间比对（`hmac.compare_digest`）。
   - 敏感接口接入 `Depends(require_sensitive_auth)`：`GET/POST /api/config`、`GET/POST /api/secrets`、`POST /api/translate`、`POST /api/translate/test`；配置了 token 或绑定非回环但缺/错 token 时返回 401（带 `WWW-Authenticate: Bearer`）。回环且未配置 token 时保持本地开箱可用。
   - `_startup` 增加兜底：非回环监听且未设置 `YUBI_WEB_TOKEN` 时拒绝启动。

### 3.3 脚本去硬编码、CI 与 README 同步
7. **`scripts/fetch_android_sdk.ps1`**
   - 移除 `D:\harness installed apps\parakeet-fr-workbench`、`D:\Android\Sdk` 硬编码；新增 `-Root` / `-Sdk` / `-Python` 参数，并支持 `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `YUBI_PYTHON` 环境变量与自动探测（默认 `<root>\android-sdk`、脚本相对路径 `_dl2.py`）；缺失时给出清晰报错。
8. **`scripts/push_models_to_phone.ps1`**
   - `Find-Adb` 移除 `D:\Android\Sdk` 与 `C:\Program Files\i4Tools9` 硬编码；解析顺序：`-Adb` 参数 → `ADB_PATH` → `ANDROID_HOME` → `ANDROID_SDK_ROOT` → `LOCALAPPDATA\Android\Sdk` → 项目 `download\platform-tools` → `PATH`；指定路径不存在或全部缺失时给出明确提示。
9. **`scripts/phone_mt_autotest.ps1`**
   - 移除 `D:\Android\Sdk\platform-tools\adb.exe` 硬编码；新增 `-Adb` 参数与 `Resolve-Adb`（`ADB_PATH` / `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `LOCALAPPDATA` / 项目 `download` / `PATH` 自动探测），缺失时抛出清晰错误。
10. **`scripts/release.py`**
    - 移除 Windows JDK 候选中的 `D:\Android\jdk-21`，改为 `YUBI_JDK21_HOME` / `JDK21_HOME` / `JAVA_HOME` 环境变量优先 + 标准安装目录自动探测（含 `LOCALAPPDATA\Programs\Eclipse Adoptium`）。
    - Android SDK 探测新增 `YUBI_ANDROID_SDK` 环境变量优先，并移除 `D:\Android\Sdk` 硬编码，保留 `local.properties`、`ANDROID_HOME` / `ANDROID_SDK_ROOT` 与平台默认路径探测。
11. **`.github/workflows/android-ci.yml`**
    - `android-check` 新增步骤「校验 ORT JAR / JNI 存在性与版本一致」：校验 `android-app/app/libs/onnxruntime-java-*.jar` 唯一且带版本、`libonnxruntime4j_jni.so` 存在非空（ELF）、`build.gradle.kts` 引用版本与 JAR 文件名一致、JNI 库内包含相同版本字符串（当前 `1.28.0`）。
    - 新增 `ios-tests` job（`runs-on: macos-latest`，`working-directory: ios-app` 执行 `swift test`），保留现有 Android 单测、Debug APK 构建与真机回归 job 不变。
12. **`README.md`**
    - 新增「多端状态」小节，以表格清晰区分：Android（主力可用）、Python 桌面工作台（本地辅助/实验，含监听与 token 说明）、iOS SwiftPM（核心引擎与单测就绪，暂未上架 App Store，App target 需配置 `NSMicrophoneUsageDescription` 与 `PrivacyInfo.xcprivacy`）。

## 三、验证命令与输出

1. **Python 语法/静态检查**
   - 命令：`python3 -B -c "import ast,pathlib; [ast.parse(pathlib.Path(f).read_text(encoding='utf-8-sig')) for f in ['app/main.py','scripts/serve.py','scripts/release.py']]; print('PY OK')"`
   - 输出：`PY OK`
2. **非回环启动拒绝**
   - 命令：`unset YUBI_WEB_TOKEN; python3 -B scripts/serve.py --host 0.0.0.0`
   - 输出：`[serve] 拒绝绑定非回环地址 '0.0.0.0'：请设置环境变量 YUBI_WEB_TOKEN 后重试，或使用默认的 127.0.0.1。`
3. **鉴权逻辑（桩对象提取函数验证，环境无 fastapi）**
   - 结果：`AUTH LOGIC OK (loopback=allow, non-loopback no token=401, Bearer/X-Yubi-Token=allow, bad=401)`
4. **ORT JAR/JNI 一致性校验（与 CI 步骤同逻辑本地执行）**
   - 输出：`ORT CHECK OK: onnxruntime-java-1.28.0.jar == gradle 1.28.0 == JNI version string, jni=111648 bytes`
5. **CI YAML 解析**
   - 命令：`ruby -ryaml -e 'YAML.load_file(".github/workflows/android-ci.yml"); puts "YAML OK"'`
   - 输出：`YAML OK`
6. **脚本硬编码扫描**
   - 命令：`grep -RnE 'D:\\|harness installed|i4Tools' scripts/fetch_android_sdk.ps1 scripts/push_models_to_phone.ps1 scripts/phone_mt_autotest.ps1 scripts/release.py`
   - 输出：无匹配（`NO HARDCODE`）
7. **iOS 单测**
   - 命令：`cd ios-app && swift test --disable-sandbox`（本会话文件沙箱下直接 `swift test` 会因 `sandbox-exec: sandbox_apply: Operation not permitted` 无法启动；加 `--disable-sandbox` 后正常运行，CI 的 `macos-latest` 无此限制）
   - 输出摘要：`PlumeEngineTests: Executed 24 tests, with 0 failures`；`PlumeCoreTests: Executed 7 tests, with 0 failures`；合计 `Executed 31 tests, with 0 failures (0 unexpected)`。
8. **改动范围核对**
   - `git status --short` 仅显示白名单内文件（iOS 三文件 + 新增 `PrivacyInfo.xcprivacy`、`app/main.py`、`scripts/` 五个脚本、`.github/workflows/android-ci.yml`、`README.md`、本报告）；未触碰 `android-app/`。

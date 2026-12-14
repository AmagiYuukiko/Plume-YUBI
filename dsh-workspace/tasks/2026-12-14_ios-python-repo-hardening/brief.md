# 任务委托书：iOS 并发与音频中断加固、Python 桌面安全、脚本与仓库治理

- **日期**：2026-12-14
- **分类**：`tasks`
- **委派方**：Antigravity（主控）
- **执行方**：DSH (DeepSeek Harness)
- **交付报告路径**：`dsh-workspace/tasks/2026-12-14_ios-python-repo-hardening/delivery-report.md`

## 1. 背景与分工边界

本次全仓审计（P0–P2）由三方严格按文件白名单并行实施，互不交叉：
- **Antigravity**：负责 Android 音频/ASR/悬浮窗/`MainActivity` 重构与最终验收。
- **Codex**：负责 Android 安全（`TarBz2`、`YubiPack`、`ModelManager`、`Prefs`、`CloudAsrClient`、`build.gradle.kts`）。
- **DSH（本任务）**：负责 iOS 工程加固、Python 桌面工作台安全与文档修正、脚本去硬编码、CI 与 `README.md` 同步。

## 2. 可修改文件白名单（严禁修改白名单以外的任何文件，尤其是 `android-app/`）

1. `ios-app/Sources/PlumeEngine/AudioCaptureManager.swift`
2. `ios-app/Sources/PlumeEngine/SessionController.swift`
3. `ios-app/Sources/PlumeEngine/SherpaBridge.swift`
4. `ios-app/Sources/PlumeCore/`（仅在必要时）
5. `ios-app/Tests/`（补充对应单测）
6. `ios-app/PrivacyInfo.xcprivacy`（新建）
7. `app/main.py`
8. `scripts/serve.py`
9. `scripts/fetch_android_sdk.ps1`
10. `scripts/push_models_to_phone.ps1`
11. `scripts/phone_mt_autotest.ps1`
12. `scripts/release.py`
13. `.github/workflows/android-ci.yml`
14. `README.md`
15. `dsh-workspace/tasks/2026-12-14_ios-python-repo-hardening/delivery-report.md`

## 3. 具体需求与验收标准

### 3.1 iOS 工程加固（P1 + P2）
- **`AudioCaptureManager.swift`**：
  - 修复 `startCapture()` 并发重入竞态：在锁内原子检查并置位启动状态，失败时正确回滚。
  - 注册并处理 `AVAudioSession` 的 `interruptionNotification`、`routeChangeNotification`、`mediaServicesWereResetNotification`（注意 `#if os(iOS)` 条件编译兼容 macOS `swift test`），通过回调或状态通知上层暂停/恢复/结束录音，停止采集时注销观察者。
- **`SessionController.swift`**：
  - 为模型切换 / `engine.unload()` 引入单调递增的 `generation`（或 `modelEpoch`）校验，避免快速切模型时旧任务卸载新加载的模型。
  - 说话人切换触发的异步 flush 保存任务句柄并取消旧任务或串行执行，避免并发 flush。
- **`SherpaBridge.swift`**：
  - 检查 `SherpaOnnxCreateOnlineStream` 返回值是否为 `nil`，失败时立即销毁刚创建的 recognizer 并抛出 `modelLoadFailed`。
- **`ios-app/PrivacyInfo.xcprivacy`**：
  - 新增标准 Apple 隐私清单（声明 UserDefaults API 原因 `CA92.1` 及无追踪声明），并在交付报告中注明 App target 需配 `NSMicrophoneUsageDescription`。
- **验证**：在 `ios-app/` 下运行 `swift test`，确保全部通过且无新增编译警告/错误。

### 3.2 Python 桌面工作台安全与文档修正（P1 + P2）
- **`scripts/serve.py` & `app/main.py`**：
  - 保持默认绑定 `127.0.0.1`；如果通过参数/环境变量绑定到非回环地址（如 `0.0.0.0`），强制要求设置 `YUBI_WEB_TOKEN` 并在 `app/main.py` 的敏感配置/密钥写接口（`/api/config`、`/api/secrets` 等）校验 `Authorization: Bearer <token>` 或 `X-Yubi-Token`，否则拒绝非回环启动或返回 401。
  - 更新 `app/main.py` 顶部过时的 Parakeet FR 专属 docstring，使其准确反映当前多模型（Cohere/Whisper/Qwen 等）桌面工作台定位。

### 3.3 脚本去硬编码、CI 与 README 同步（P2）
- **`scripts/fetch_android_sdk.ps1`、`push_models_to_phone.ps1`、`phone_mt_autotest.ps1`、`release.py`**：
  - 移除写死的个人本机 Windows 绝对路径，改为参数 + 环境变量（如 `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `ADB_PATH`）+ 自动探测，缺失时给出清晰报错提示。
- **`.github/workflows/android-ci.yml`**：
  - 保留现有 Android 单测与构建步骤，补充：检查 `libonnxruntime4j_jni.so` 与 `onnxruntime-java-*.jar` 存在性及版本一致性；新增 `ios-tests` job（`macos-latest` 上运行 `cd ios-app && swift test`）。
- **`README.md`**：
  - 补充“多端状态”小节，清晰区分 Android（主力可用）、Python 桌面工作台（本地辅助/实验）、iOS SwiftPM 工程（核心引擎与单测就绪，暂未上架 App Store）。

## 4. 交付要求
- 严禁修改 `android-app/` 下任何文件。
- 完成后将修改清单、验证命令与输出写入 `dsh-workspace/tasks/2026-12-14_ios-python-repo-hardening/delivery-report.md`。

# 任务委托书：说话人分离下载核心 + 双引擎拾音浮窗静音优化与文档

- **日期**：2026-12-13
- **任务目录**：`dsh-workspace/tasks/2026-12-13_diarization-dl-and-overlay-polish/`
- **协作方**：DSH (DeepSeek Harness)
- **主控方**：Antigravity（并行负责 ORT 单库瘦身、SHA-256 实测回填、`ModelManager.kt` 网络实现与 `MainActivity.kt` / `drawer_params.xml` 联调）

---

## 1. 任务背景
Plume-语笔正在推进三项高价值收口：
1. APK 体积瘦身 + 模型真实 SHA-256 校验（主控负责）；
2. 说话人分离（Pyannote-3.0 + 3D-Speaker）一键下载 + 跑完自动释放内存（DSH 负责纯 Kotlin 下载计划/状态机与单测，主控接入 `ModelManager` 与 UI）；
3. 「全局实时同传悬浮字幕（双引擎拾音浮窗）」（悬浮窗主体已完成，需将系统内录静音检测阈值优化到 3.5 秒并补齐产品定位与使用说明文档）。

---

## 2. 严格文件白名单（禁止修改名单外文件）
你**只允许**创建或修改以下 5 个文件：
1. `android-app/app/src/main/java/com/yg/frenchasr/core/DiarizationDownload.kt`（新建）
2. `android-app/app/src/test/java/com/yg/frenchasr/core/DiarizationDownloadTest.kt`（新建）
3. `android-app/app/src/main/java/com/yg/frenchasr/audio/PlaybackCapture.kt`（修改）
4. `docs/OVERLAY_SUBTITLE_GUIDE.md`（新建）
5. `dsh-workspace/tasks/2026-12-13_diarization-dl-and-overlay-polish/delivery-report.md`（新建）

严禁修改 `MainActivity.kt`、`ModelManager.kt`、`ModelDownloadSource.kt`、`build.gradle.kts` 或其他任何业务源码。

---

## 3. 具体需求与契约

### 3.1 `core/DiarizationDownload.kt`（纯 Kotlin，零 Android 依赖）
读取 `android-app/app/src/main/java/com/yg/frenchasr/core/SpeakerDiarization.kt` 与 `ModelDownloadSource.kt`，严格复用其已有类型（`DiarizationModels`、`MirrorCandidate`、`ModelDownloadSource`）：
- 定义下载资产枚举 `enum class DiarizationAsset(val shaKey: String, val label: String, val approxMb: Int, val isTarBz2: Boolean)`：
  - `SEGMENTATION(shaKey = "diarization-seg", label = "Pyannote 分段模型", approxMb = 7, isTarBz2 = true)`
  - `EMBEDDING(shaKey = "diarization-emb", label = "3D-Speaker 声纹模型", approxMb = 38, isTarBz2 = false)`
- 定义单项下载计划 `data class DiarizationAssetPlan(val asset: DiarizationAsset, val fileName: String, val candidates: List<MirrorCandidate>, val expectedSha256: String?)`
- 定义聚合进度模型 `data class DiarizationDownloadProgress(val stepIndex: Int, val totalSteps: Int, val assetLabel: String, val downloadedBytes: Long, val totalBytes: Long, val overallPercent: Int, val stage: String)`
- 定义 `object DiarizationDownload`：
  - `const val TOTAL_APPROX_MB = 45`
  - `fun targetDir(modelsRoot: File): File = File(modelsRoot, "diarization")`
  - `fun buildPlan(customMirrorBase: String? = null, preferChinaMirrors: Boolean = true, sha256Overrides: Map<String, String> = emptyMap()): List<DiarizationAssetPlan>`：
    - 生成 `[SEGMENTATION, EMBEDDING]` 两步计划；
    - `candidates` 来自 `DiarizationModels.segmentationCandidates(customMirrorBase)` / `embeddingCandidates(customMirrorBase)`，当 `preferChinaMirrors == true` 时，把国内镜像（ModelScope / gh-proxy，保留自定义镜像首位）排在 GitHub 直连之前；
    - `expectedSha256` 通过 `ModelDownloadSource.expectedSha256(asset.shaKey, sha256Overrides)` 读取。
  - `fun computeOverallPercent(stepIndex: Int, totalSteps: Int, stepDownloaded: Long, stepTotal: Long): Int`：将多步下载平滑折算为 `0..100` 整体百分比。
  - `fun cleanInstalled(modelsRoot: File): Boolean`：同时清理 `models/diarization/` 与 `models/` 根目录下的分段目录及声纹文件，返回删除结果。

### 3.2 `DiarizationDownloadTest.kt`
覆盖：
- 两步计划结构、文件名、`isTarBz2` 标志、SHA-256 key 覆盖优先级；
- `preferChinaMirrors = true` 与 `false` 的镜像排序正确性（自定义镜像始终排第一且无重复）；
- `computeOverallPercent` 边界值（0%、中间步、未知总字节、100%）；
- `cleanInstalled` 在临时目录下正确清理 `diarization/` 与根目录残留且不误删其他 ASR 模型目录。

### 3.3 `audio/PlaybackCapture.kt`
- 新增可选回调参数 `private val onSilenceDetected: ((Double) -> Unit)? = null`（带默认值 `null`，确保 100% 向后兼容所有调用方）；
- 将静音触发计数阈值由 `50` 调整为 `35`（约 3.5 秒，落在 3–5 秒最佳实践区间）；
- 触发时调用 `onSilenceDetected?.invoke(silentChunks * (CHUNK.toDouble() / SAMPLE_RATE))` 并保留 `onError("已连续静音 3.5 秒：当前应用可能禁止内录，可一键切外放拾音")` 提示；
- 当重新检测到非零音频后允许再次检测（避免只提醒一次后彻底失效，或冷却 15 秒避免刷屏）。

### 3.4 `docs/OVERLAY_SUBTITLE_GUIDE.md`
面向开发与国内发行运营，简明写清：
1. 产品定位：「全局实时同传悬浮字幕（双引擎拾音浮窗）」与商业上架合规话术（明确说明 Android 10+ 底层禁止普通 App 内录蜂窝通话与微信语音，严禁在淘宝/闲鱼承诺“直录电话内音”）；
2. 模式 1（系统内录）vs 模式 2（麦克风/外放拾音）适用场景与兼容性对照表；
3. 悬浮窗交互指引（顶栏入口、权限授权、曜石黑/暖纸白切换、屏边呼吸胶囊、3.5 秒静音一键切麦克风）。

---

## 4. 验收标准
1. 严格不触碰白名单外文件；
2. Kotlin 语法与现有 `SpeakerDiarization.kt` / `ModelDownloadSource.kt` / `PlaybackCapture.kt` 签名 100% 兼容；
3. 完成后在 `dsh-workspace/tasks/2026-12-13_diarization-dl-and-overlay-polish/delivery-report.md` 简述交付清单与关键设计。

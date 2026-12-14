# 交付报告：说话人分离下载核心 + 双引擎拾音浮窗静音优化与文档

- **任务目录**：`dsh-workspace/tasks/2026-12-13_diarization-dl-and-overlay-polish/`
- **日期**：2026-12-13
- **执行方**：DSH（DeepSeek Harness）
- **Session ID**：`session-e786b3da-4d5b-4ca1-aa95-ab7f849fe936`
- **协作**：Antigravity（主控，负责 `ModelManager.kt` 网络实现、`MainActivity.kt` / `drawer_params.xml` 联调、ORT 瘦身与 SHA 实测）

---

## 1. 交付清单（严格白名单，5/5）

| # | 文件 | 类型 | 说明 |
|---|---|---|---|
| 1 | `android-app/app/src/main/java/com/yg/frenchasr/core/DiarizationDownload.kt` | 新建 | 纯 Kotlin 下载计划 / 进度折算 / 清理（零 Android 依赖） |
| 2 | `android-app/app/src/test/java/com/yg/frenchasr/core/DiarizationDownloadTest.kt` | 新建 | 11 个用例，覆盖计划结构、镜像排序、进度边界、清理安全 |
| 3 | `android-app/app/src/main/java/com/yg/frenchasr/audio/PlaybackCapture.kt` | 修改 | 3.5 秒静音判定 + 可选回调 + 15 秒冷却 + 可重复检测 |
| 4 | `docs/OVERLAY_SUBTITLE_GUIDE.md` | 新建 | 产品定位/合规红线、双模式对照、浮窗交互、文案红黑榜、排障与验收 |
| 5 | `dsh-workspace/tasks/2026-12-13_diarization-dl-and-overlay-polish/delivery-report.md` | 新建 | 本文件 |

**白名单自查**：`git status --short` 中由本次任务产生的改动只有上述 5 个文件（`PlaybackCapture.kt` 为 `M`，其余为 `??`）。仓库里其他 `M`（`build.gradle.kts`、`AndroidManifest.xml`、`MainActivity.kt`、`activity_main.xml`）与 `??`（`OverlaySubtitle.kt`、`FloatingSubtitleController.kt`、`ic_overlay.xml`、`OverlaySubtitleTest.kt`、`.github/`）均为主控既有改动，本次**未触碰**。

---

## 2. `DiarizationDownload.kt` 关键设计

### 2.1 复用的既有类型（零重复造轮子）

- 文件名/目录名/镜像地址：`DiarizationModels.SEG_ARCHIVE`、`EMB_FILE`、`SEG_DIR`、`segmentationCandidates()`、`embeddingCandidates()`；
- 镜像候选类型：`MirrorCandidate`；
- 哈希清单与覆盖优先级：`ModelDownloadSource.expectedSha256(shaKey, overrides)`。

### 2.2 对外契约

```kotlin
enum class DiarizationAsset(shaKey, label, approxMb, isTarBz2) {
    SEGMENTATION("diarization-seg", "Pyannote 分段模型", 7, true),
    EMBEDDING("diarization-emb", "3D-Speaker 声纹模型", 38, false)
}

data class DiarizationAssetPlan(asset, fileName, candidates, expectedSha256)
data class DiarizationDownloadProgress(stepIndex, totalSteps, assetLabel,
                                        downloadedBytes, totalBytes, overallPercent, stage)

object DiarizationDownload {
    const val TOTAL_APPROX_MB = 45
    fun targetDir(modelsRoot: File): File                       // <modelsRoot>/diarization
    fun buildPlan(customMirrorBase, preferChinaMirrors, sha256Overrides): List<DiarizationAssetPlan>
    fun computeOverallPercent(stepIndex, totalSteps, stepDownloaded, stepTotal): Int
    fun cleanInstalled(modelsRoot: File): Boolean
}
```

### 2.3 设计要点

1. **计划生成**：`DiarizationAsset.entries` 固定产出 `[SEGMENTATION, EMBEDDING]` 两步，`fileName` 由枚举派生（`SEG_ARCHIVE` / `EMB_FILE`），`isTarBz2` 直接作为「下载后是否解压」的依据（`needsExtract`）。
2. **镜像排序（`prioritize`）**：
   - 自定义镜像无条件置顶（用户自建源通常最快、最可控），其余保持 `DiarizationModels` 给出的相对顺序；
   - `preferChinaMirrors = true` 时把国内候选整体前移，且国内组内 **ModelScope → gh-proxy**（ModelScope 直连通常优于 gh-proxy 二次反代），GitHub 直连兜底；
   - `preferChinaMirrors = false` 时完全保留 `自定义 → GitHub → gh-proxy → ModelScope`；
   - 结果按 URL（trim + 小写 + 去结尾 `/`）去重并保序，因此「自定义镜像填成 GitHub 官方地址」时不会出现同 URL 两条。
   - 国内判定同时看 `name`（「国内」「ModelScope」「魔搭」）与 URL 前缀/`gh-proxy.`，即使后续改名也不会误排。
3. **整体百分比（`computeOverallPercent`）**：`100 × (stepIndex + min(1, downloaded/total)) / totalSteps`，**截断取整**而非四舍五入——否则最后 0.5% 就会提前显示 100%。`total <= 0`（HEAD 未给 Content-Length）时按「已完成几步」折算（第 2 步起步 50%），`stepIndex >= totalSteps` 视为全部完成返回 100，负值/超额全部钳位。
4. **清理（`cleanInstalled`）**：一次覆盖新布局 `models/diarization/`、旧版根目录布局（`SEG_DIR` 目录 + `EMB_FILE` 文件，`DiarizationModels.resolve` 仍兼容）、以及根目录残留的 `*.tar.bz2` / `*.part` 半成品；返回「清理后所有目标均不存在」，因此对不存在目录天然幂等且可安全重复调用，不会因为某一项删除失败而误报成功。
5. **给主控的便捷钩子**：`targetFile(modelsRoot, plan)`、`partFile(modelsRoot, plan)`（`.part` 续传文件）、`progressFor(plans, stepIndex, downloaded, total, stage)`（自动钳位步骤号、补 `assetLabel`、算 `overallPercent`）、`installedTargets(modelsRoot)`（展示占用/测试断言）。

### 2.4 建议的 `ModelManager` 接法（主控实现，本次未改）

```kotlin
val plans = DiarizationDownload.buildPlan(settings.mirrorBase, settings.preferChinaMirrors)
plans.forEachIndexed { i, plan ->
    // 1) 下载到 DiarizationDownload.partFile(modelsRoot, plan)，Range 续传
    // 2) 有 expectedSha256 时用 ModelDownloadSource.verifySha256(part, plan.expectedSha256)
    // 3) plan.needsExtract -> TarBz2 解压到 DiarizationDownload.targetDir(modelsRoot)
    //    否则 rename 到 DiarizationDownload.targetFile(modelsRoot, plan)
    // 4) 全程用 DiarizationDownload.progressFor(plans, i, done, total, stage) 推 UI
}
// 关闭说话人分离时：DiarizationDownload.cleanInstalled(modelsRoot)
```

---

## 3. `PlaybackCapture.kt` 改动细节

| 项 | 改动前 | 改动后 |
|---|---|---|
| 构造参数 | `ctx, onPcm, onError` | 追加 `onSilenceDetected: ((Double) -> Unit)? = null`（默认值 → 100% 向后兼容） |
| 静音阈值 | `silentChunks == 50`（5 s） | `silentChunks >= SILENCE_ALERT_CHUNKS`（**35 块 = 3.5 s**） |
| 提示文案 | 「已经采集 5 秒静音：这个 App 可能不允许被内录」 | 「已连续静音 3.5 秒：当前应用可能禁止内录，可一键切外放拾音」（保留「静音」关键词，`MainActivity` 的浮窗横幅判定继续生效） |
| 回调 | 无 | `onSilenceDetected?.invoke(silentChunks * (CHUNK.toDouble() / SAMPLE_RATE))` → `3.5`（秒） |
| 重复检测 | 整段静音只报一次，且无跨轮抑制 | 重新出现非零音频即 `silentChunks = 0` + 允许再次提醒；本轮只提醒一次（`alertedThisRun`）；跨轮 15 s 冷却（`SILENCE_ALERT_COOLDOWN_MS`）防刷屏 |

- 新增常量：`SILENCE_ALERT_CHUNKS = 35`、`SILENCE_ALERT_COOLDOWN_MS = 15_000L`、`SILENCE_HINT`（文案单一来源，便于测试与客服对齐）。
- 回调在采集线程触发，KDoc 已注明 UI 需自行切主线程；`MainActivity` 现有 `onError` toast 路径无需改动即可继续工作。
- 判定仍基于「整块样本峰值为 0」，未引入 RMS 阈值——避免把「极小底噪」误判为静音而打断正常内录（该权衡已写入文档 §3.4 的注意事项）。

---

## 4. `docs/OVERLAY_SUBTITLE_GUIDE.md` 结构

1. **产品定位**：双引擎（系统内录 / 麦克风外放）定义、五条对外卖点、隐私边界（音频不上传，只有云端翻译上传文本）。
2. **合规红线**：Android 10+ 系统禁止普通 App 采集蜂窝通话与第三方语音通话（`USAGE_VOICE_COMMUNICATION` 不匹配 + `setAllowedCapturePolicy` 可拒绝）；明令禁止在淘宝/闲鱼承诺「直录电话内音」，给出合规替代话术。
3. **模式对照表**：系统要求、授权、音源、典型场景、优缺点、静音兜底、音频去向 7 个维度 + 选择建议。
4. **交互指引**：顶栏入口（`btnOverlayTop`）与两级授权（悬浮窗 / 投屏确认）、六个控件逐项行为、拖拽钳位、字幕区信息密度（2 条定稿 + 1 行草稿）、屏边呼吸胶囊（四种状态文案、吸附、点击展开）、**3.5 秒静音 → 一键切麦克风**完整时序。
5. **典型流程**：视频/网课、线上会议、线下会议、电话外放四条路径。
6. **实现要点表**：窗口类型与 `FLAG_NOT_FOCUSABLE`、状态机、主题取色、钳位参数、静音常量、前台服务、回调接线、隐私边界。
7. **电商文案红黑榜** + 必附免责声明。
8. **排障表**（8 类现象）+ **发版验收清单**（9 项，含 3.5 s ±0.3 s 静音用例）。
9. 相关文件索引（含 `OverlaySubtitleTest`、`DIARIZATION.md` 叠加使用的内存提示）。

---

## 5. 验证结果

| 项目 | 命令 | 结果 |
|---|---|---|
| 新增单测（仅本套件） | `./gradlew :app:testDebugUnitTest --offline --tests "com.yg.frenchasr.core.DiarizationDownloadTest"` | **BUILD SUCCESSFUL**，11/11 通过 |
| 全量单测 | `./gradlew :app:testDebugUnitTest --offline` | **BUILD SUCCESSFUL**，`tests=303 failures=0 errors=0 skipped=0` |
| Debug 构建 | `./gradlew :app:assembleDebug --offline` | **BUILD SUCCESSFUL** |

> `PlaybackCapture.kt` 随 `compileDebugKotlin` 一并编译通过，证明新增可选参数与调用方（`MainActivity` 三参调用）100% 兼容。

新增用例覆盖（`DiarizationDownloadTest`，11 个）：

1. 两步计划结构 / 文件名 / `isTarBz2` / 标签 / 体量合计 45 MB / 默认不校验；
2. `targetDir` / `targetFile` / `partFile` 路径；
3. SHA 覆盖优先级（trim + 小写、空白关闭、单键覆盖、无关键不串味、与 `expectedSha256` 一致）；
4. 国内优先排序（三步顺序 + URL 断言 + 「国内在 GitHub 之前」）；
5. 海外优先排序（GitHub 直连第一）；
6. 自定义镜像恒首位、无 `//`、无重复、带/不带结尾 `/` 等价、与官方地址撞车时去重；
7. 空白/`null` 自定义镜像被忽略；
8. `computeOverallPercent` 边界（0%、25%、75%、总字节未知 50%、负数总长、超额、100%、越界步骤、99.9% 不提前打满、三步计划）；
9. `progressFor` 步骤号钳位 / 标签填充 / 负数归零 / `stepText`；
10. `cleanInstalled` 清 `diarization/`、根目录旧布局、压缩包与 `.part`，且不误删 `sherpa-onnx-whisper-turbo`、`onnx/opus-fr-zh`、名字相近的 `sherpa-onnx-pyannote-not-really`；
11. `cleanInstalled` 幂等、目录缺失不抛异常、清理后可再次清理。

---

## 6. 边界与后续（留给主控）

1. **未接线**：`ModelManager.kt` 尚未调用 `DiarizationDownload`（白名单外），`MainActivity` 尚未传 `onSilenceDetected`；两者均为纯增量接入，参考 §2.4 与 §3。
2. **SHA 清单仍为空**：`ModelDownloadSource.EXPECTED_SHA256` 未登记 `diarization-seg` / `diarization-emb`，因此当前计划 `expectedSha256 == null` → 跳过校验。待主控实测官方包后填入 64 位 hex 即自动生效，**本次未编造任何哈希**。
3. **3.5 秒判定的已知盲区**：仅识别「整块全零」，目标 App 若输出极低底噪则不会触发（已写入文档排障表）。
4. **UI 线程**：`onSilenceDetected` 在采集线程回调，接入时请 `runOnUiThread` / `ui.post`。

package com.yg.frenchasr.core

import java.io.File
import java.util.Locale

/**
 * 说话人分离「两件套」的下载编排（纯 Kotlin，零 Android 依赖，可直接 JVM 单测）。
 *
 * 说话人分离需要两个互补的模型：
 *  1. **Pyannote 分段模型**（`.tar.bz2` 压缩包，约 7 MB，解压后得到 `model.onnx` 目录）；
 *  2. **3D-Speaker 声纹模型**（裸 `.onnx` 文件，约 38 MB，直接落盘）。
 *
 * 本文件只负责「下什么、从哪下、算到百分之几、怎么清干净」这些纯逻辑，
 * 真正的 HTTP / Range 续传 / 解压由 `cloud/ModelManager.kt` 负责，UI 只消费
 * [DiarizationDownloadProgress]。这样下载计划可以被单测钉死，而不用连真机。
 *
 * 与既有类型的关系（严禁在本文件重复造轮子）：
 *  - 文件名、镜像地址、目录名全部来自 [DiarizationModels]；
 *  - 镜像候选类型是 [MirrorCandidate]、哈希清单来自 [ModelDownloadSource]。
 */
enum class DiarizationAsset(
    /** SHA-256 清单里的键（`ModelDownloadSource.EXPECTED_SHA256` / 用户覆盖表共用）。 */
    val shaKey: String,
    /** 进度文案里给人看的名字。 */
    val label: String,
    /** 粗略体积（MB），只用于下载前的空间预估，不参与进度计算。 */
    val approxMb: Int,
    /** 是否为 `.tar.bz2` 压缩包（需要解压）；`false` 表示裸模型文件直接落盘。 */
    val isTarBz2: Boolean
) {
    SEGMENTATION(
        shaKey = "diarization-seg",
        label = "Pyannote 分段模型",
        approxMb = 7,
        isTarBz2 = true
    ),
    EMBEDDING(
        shaKey = "diarization-emb",
        label = "3D-Speaker 声纹模型",
        approxMb = 38,
        isTarBz2 = false
    );

    /** 落盘文件名：分段是 `sherpa-onnx-pyannote-segmentation-3-0.tar.bz2`，声纹是裸 `.onnx`。 */
    val fileName: String
        get() = when (this) {
            SEGMENTATION -> DiarizationModels.SEG_ARCHIVE
            EMBEDDING -> DiarizationModels.EMB_FILE
        }
}

/**
 * 单个资产的下载计划。
 *
 * [candidates] 已按「国内优先 / 海外优先」重排且按 URL 去重，下载器只需顺序尝试；
 * [expectedSha256] 为 `null` 表示「没登记哈希」——此时**跳过校验**（宁可放过，不能拿假哈希把人坑死）。
 */
data class DiarizationAssetPlan(
    val asset: DiarizationAsset,
    val fileName: String,
    val candidates: List<MirrorCandidate>,
    val expectedSha256: String?
) {
    val label: String get() = asset.label

    /** 首选下载源（计划永远至少有一个候选；为空时返回 `null` 由调用方兜底报错）。 */
    val primaryCandidate: MirrorCandidate? get() = candidates.firstOrNull()

    /** 该资产下载完成后是否需要解压（`.tar.bz2`）。 */
    val needsExtract: Boolean get() = asset.isTarBz2
}

/**
 * 聚合进度（UI 直接渲染）。
 *
 * [stepIndex] 从 0 开始；[totalSteps] 恒为 2；[overallPercent] 是**跨步骤**折算后的 0..100，
 * 避免「第一步 100% → 归零 → 第二步再 100%」的进度条反复横跳。
 */
data class DiarizationDownloadProgress(
    val stepIndex: Int,
    val totalSteps: Int,
    val assetLabel: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val overallPercent: Int,
    val stage: String
) {
    /** 例如 `第 1/2 步 · Pyannote 分段模型`。 */
    val stepText: String get() = "第 ${stepIndex + 1}/$totalSteps 步 · $assetLabel"

    /** 当前步骤的字节进度；总字节未知时返回 0。 */
    val stepPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
}

object DiarizationDownload {

    /** 两个资产合计约 45 MB（7 + 38），下载前做空间预估用。 */
    const val TOTAL_APPROX_MB = 45

    /** 模型落盘子目录名：`models/diarization/`（与 [DiarizationModels.resolve] 的优先路径一致）。 */
    const val DIR_NAME = "diarization"

    private const val CUSTOM_MIRROR_NAME = "自定义镜像"

    /** 下载目标目录：`<modelsRoot>/diarization/`。 */
    fun targetDir(modelsRoot: File): File = File(modelsRoot, DIR_NAME)

    /** 某个资产的最终落盘路径（压缩包或裸 `.onnx`）。 */
    fun targetFile(modelsRoot: File, plan: DiarizationAssetPlan): File =
        File(targetDir(modelsRoot), plan.fileName)

    /** 断点续传用的临时文件（`.part`），解压/校验通过后才改名为 [targetFile]。 */
    fun partFile(modelsRoot: File, plan: DiarizationAssetPlan): File =
        File(targetDir(modelsRoot), plan.fileName + ".part")

    /**
     * 生成 `[SEGMENTATION, EMBEDDING]` 两步下载计划。
     *
     * @param customMirrorBase 用户自定义镜像根地址（可空；自动补结尾 `/`，始终排第一）。
     * @param preferChinaMirrors `true` 时把 ModelScope / gh-proxy 排到 GitHub 直连之前；
     *   `false` 时保持 [DiarizationModels] 给出的「自定义 → GitHub → gh-proxy → ModelScope」。
     * @param sha256Overrides 临时覆盖哈希表（优先于 [ModelDownloadSource.EXPECTED_SHA256]；
     *   值为空白等于显式关闭该资产的校验）。
     */
    fun buildPlan(
        customMirrorBase: String? = null,
        preferChinaMirrors: Boolean = true,
        sha256Overrides: Map<String, String> = emptyMap()
    ): List<DiarizationAssetPlan> = DiarizationAsset.entries.map { asset ->
        val raw = when (asset) {
            DiarizationAsset.SEGMENTATION -> DiarizationModels.segmentationCandidates(customMirrorBase)
            DiarizationAsset.EMBEDDING -> DiarizationModels.embeddingCandidates(customMirrorBase)
        }
        DiarizationAssetPlan(
            asset = asset,
            fileName = asset.fileName,
            candidates = prioritize(raw, preferChinaMirrors),
            expectedSha256 = ModelDownloadSource.expectedSha256(asset.shaKey, sha256Overrides)
        )
    }

    /**
     * 重排镜像候选：
     *  - 自定义镜像永远第一位（用户自己挂的源通常最快、最可控）；
     *  - [preferChinaMirrors] 为 `true` 时国内镜像（ModelScope → gh-proxy）整体排到 GitHub 直连之前；
     *  - 结果按 URL（忽略大小写、忽略结尾 `/`）去重，保持首次出现的顺序。
     */
    fun prioritize(
        candidates: List<MirrorCandidate>,
        preferChinaMirrors: Boolean = true
    ): List<MirrorCandidate> {
        if (candidates.size <= 1) return candidates.toList()

        val custom = candidates.filter { it.name == CUSTOM_MIRROR_NAME }
        val rest = candidates.filterNot { it.name == CUSTOM_MIRROR_NAME }

        val ordered = if (!preferChinaMirrors) {
            rest
        } else {
            val domestic = rest.filter { isDomesticMirror(it) }
                // ModelScope 直连通常比 gh-proxy 二次反代更快，先试它
                .sortedBy { if (isModelScopeMirror(it)) 0 else 1 }
            val overseas = rest.filterNot { isDomesticMirror(it) }
            domestic + overseas
        }

        val seen = LinkedHashMap<String, MirrorCandidate>()
        for (candidate in custom + ordered) {
            val key = candidate.url.trim().lowercase(Locale.US).removeSuffix("/")
            if (!seen.containsKey(key)) seen[key] = candidate
        }
        return seen.values.toList()
    }

    /**
     * 把多步下载平滑折算成 `0..100` 的整体百分比。
     *
     * 公式：`(stepIndex + stepDownloaded / stepTotal) / totalSteps * 100`，向下取整。
     *  - [stepTotal] 未知（`<= 0`）时只按「已完成几步」折算（第 2 步起步即 50%）；
     *  - 取整用截断而非四舍五入，避免最后 1% 还没下完就显示 100%；
     *  - [stepIndex] `>= totalSteps` 视为全部完成，直接 100。
     */
    fun computeOverallPercent(
        stepIndex: Int,
        totalSteps: Int,
        stepDownloaded: Long,
        stepTotal: Long
    ): Int {
        if (totalSteps <= 0) return 0
        if (stepIndex >= totalSteps) return 100
        val index = stepIndex.coerceAtLeast(0)
        val fraction = if (stepTotal <= 0L || stepDownloaded <= 0L) {
            0.0
        } else {
            (stepDownloaded.toDouble() / stepTotal.toDouble()).coerceIn(0.0, 1.0)
        }
        val overall = 100.0 * (index + fraction) / totalSteps.toDouble()
        return overall.toInt().coerceIn(0, 100)
    }

    /** 组装一条可直接丢给 UI 的聚合进度（[stepIndex] 越界时自动钳位到最后一步）。 */
    fun progressFor(
        plans: List<DiarizationAssetPlan>,
        stepIndex: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        stage: String
    ): DiarizationDownloadProgress {
        val total = plans.size
        val index = if (total <= 0) 0 else stepIndex.coerceIn(0, total - 1)
        return DiarizationDownloadProgress(
            stepIndex = index,
            totalSteps = total,
            assetLabel = plans.getOrNull(index)?.label.orEmpty(),
            downloadedBytes = downloadedBytes.coerceAtLeast(0L),
            totalBytes = totalBytes.coerceAtLeast(0L),
            overallPercent = computeOverallPercent(index, total, downloadedBytes, totalBytes),
            stage = stage.trim()
        )
    }

    /**
     * 说话人分离可能留下的全部落盘痕迹（只读视图，供 UI 展示占用空间与测试断言用）：
     *  - `models/diarization/`（新布局）；
     *  - `models/sherpa-onnx-pyannote-segmentation-3-0/` 与 `models/<声纹>.onnx`（旧版根目录布局，[DiarizationModels.resolve] 仍兼容）；
     *  - 根目录残留的压缩包与 `.part` 半成品。
     */
    fun installedTargets(modelsRoot: File): List<File> = listOf(
        File(modelsRoot, DIR_NAME),
        File(modelsRoot, DiarizationModels.SEG_DIR),
        File(modelsRoot, DiarizationModels.EMB_FILE),
        File(modelsRoot, DiarizationModels.SEG_ARCHIVE),
        File(modelsRoot, DiarizationModels.SEG_ARCHIVE + ".part"),
        File(modelsRoot, DiarizationModels.EMB_FILE + ".part")
    )

    /**
     * 一键清理说话人分离的全部文件（保留其他 ASR 模型目录）。
     *
     * @return `true` 表示清理后所有目标都不存在（原本就没有也算 `true`，可安全重复调用）。
     */
    fun cleanInstalled(modelsRoot: File): Boolean {
        val targets = installedTargets(modelsRoot)
        for (target in targets) {
            if (!target.exists()) continue
            runCatching { target.deleteRecursively() }
                .onFailure { if (target.exists() && target.isFile) runCatching { target.delete() } }
        }
        return targets.none { it.exists() }
    }

    // ---- 内部工具 ----

    private fun isDomesticMirror(candidate: MirrorCandidate): Boolean {
        val url = candidate.url.lowercase(Locale.US)
        return candidate.name.contains("国内") ||
            candidate.name.contains("ModelScope") ||
            candidate.name.contains("魔搭") ||
            url.startsWith("https://modelscope.cn/") ||
            url.contains("gh-proxy.")
    }

    private fun isModelScopeMirror(candidate: MirrorCandidate): Boolean =
        candidate.name.contains("ModelScope") ||
            candidate.url.lowercase(Locale.US).startsWith("https://modelscope.cn/")
}

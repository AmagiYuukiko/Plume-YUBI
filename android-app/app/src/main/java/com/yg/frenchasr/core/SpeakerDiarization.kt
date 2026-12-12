package com.yg.frenchasr.core

import java.io.File
import java.util.Locale

/** 说话人分离输出的单条语音段（时间单位：秒，speaker 从 0 开始编号）。 */
data class DiarizationSegment(
    val startSec: Double,
    val endSec: Double,
    val speaker: Int,
    val confidence: Float = 1f
)

/** 解析出的说话人分离模型文件（Pyannote 分段 + 3D-Speaker 声纹）。 */
data class DiarizationResolvedPaths(
    val segmentationModel: File,
    val embeddingModel: File
)

/** 单个说话人的统计摘要（用于 UI 概览与导出附注）。 */
data class SpeakerStats(
    val label: String,
    val utteranceCount: Int,
    val totalSec: Double
)

/**
 * 说话人分离模型描述、镜像源、目录解析与内存评估（纯 Kotlin，零 Android 依赖）。
 */
object DiarizationModels {

    const val SEG_DIR = "sherpa-onnx-pyannote-segmentation-3-0"
    const val EMB_FILE = "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"
    const val ESTIMATED_RAM_MB = 260

    const val SEG_ARCHIVE = "$SEG_DIR.tar.bz2"

    const val SEG_GITHUB_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/$SEG_ARCHIVE"
    const val SEG_GHPROXY_URL =
        "https://gh-proxy.com/$SEG_GITHUB_URL"
    const val SEG_MODELSCOPE_URL =
        "https://modelscope.cn/models/k2-fsa/sherpa-onnx-speaker-segmentation-models/resolve/master/$SEG_ARCHIVE"

    const val EMB_GITHUB_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/$EMB_FILE"
    const val EMB_GHPROXY_URL =
        "https://gh-proxy.com/$EMB_GITHUB_URL"
    const val EMB_MODELSCOPE_URL =
        "https://modelscope.cn/models/k2-fsa/sherpa-onnx-speaker-recongition-models/resolve/master/$EMB_FILE"

    private val SEG_CANDIDATE_FILES = listOf("model.onnx", "model.int8.onnx")

    /** Pyannote 分段压缩包的多源镜像候选（自定义镜像 → GitHub 直连 → gh-proxy → ModelScope）。 */
    fun segmentationCandidates(customMirrorBase: String? = null): List<MirrorCandidate> =
        buildCandidates(
            fileName = SEG_ARCHIVE,
            githubUrl = SEG_GITHUB_URL,
            ghproxyUrl = SEG_GHPROXY_URL,
            modelscopeUrl = SEG_MODELSCOPE_URL,
            customMirrorBase = customMirrorBase
        )

    /** 3D-Speaker 声纹模型的多源镜像候选（自定义镜像 → GitHub 直连 → gh-proxy → ModelScope）。 */
    fun embeddingCandidates(customMirrorBase: String? = null): List<MirrorCandidate> =
        buildCandidates(
            fileName = EMB_FILE,
            githubUrl = EMB_GITHUB_URL,
            ghproxyUrl = EMB_GHPROXY_URL,
            modelscopeUrl = EMB_MODELSCOPE_URL,
            customMirrorBase = customMirrorBase
        )

    private fun buildCandidates(
        fileName: String,
        githubUrl: String,
        ghproxyUrl: String,
        modelscopeUrl: String,
        customMirrorBase: String?
    ): List<MirrorCandidate> {
        val ordered = LinkedHashMap<String, MirrorCandidate>()
        fun add(name: String, url: String) {
            val key = url.lowercase(Locale.US)
            if (!ordered.containsKey(key)) ordered[key] = MirrorCandidate(name, url)
        }
        val custom = customMirrorBase?.trim()
        if (!custom.isNullOrBlank()) {
            val base = if (custom.endsWith("/")) custom else "$custom/"
            add("自定义镜像", base + fileName)
        }
        add("GitHub 直连", githubUrl)
        add("国内加速镜像", ghproxyUrl)
        add("ModelScope 镜像", modelscopeUrl)
        return ordered.values.toList()
    }

    /**
     * 在 [modelsRoot] 下解析说话人分离所需模型文件：
     * 优先检查 `diarization/` 子目录，再回退到 [modelsRoot] 根目录。
     */
    fun resolve(modelsRoot: File): DiarizationResolvedPaths? {
        if (!modelsRoot.isDirectory) return null
        val roots = listOf(File(modelsRoot, "diarization"), modelsRoot)

        val segModel = roots.firstNotNullOfOrNull { root ->
            val segDir = File(root, SEG_DIR)
            if (!segDir.isDirectory) return@firstNotNullOfOrNull null
            SEG_CANDIDATE_FILES
                .asSequence()
                .map { File(segDir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
        } ?: return null

        val embModel = roots
            .asSequence()
            .map { File(it, EMB_FILE) }
            .firstOrNull { it.isFile && it.length() > 0L }
            ?: return null

        return DiarizationResolvedPaths(
            segmentationModel = segModel,
            embeddingModel = embModel
        )
    }

    fun isInstalled(modelsRoot: File): Boolean = resolve(modelsRoot) != null

    /**
     * 评估当前 ASR 模型与说话人分离模型叠加后的内存风险。
     * 估算占用 `asrModel.ramMb + ESTIMATED_RAM_MB`，若超过设备总内存 65% 或在 <= 8192 MB 设备上搭配 `cohere-2b`
     * 则返回清晰中文提示，否则返回 `null`。
     */
    fun ramWarning(asrModel: ModelSpec, totalRamMb: Int): String? {
        if (totalRamMb <= 0) return null
        val estimatedMb = asrModel.ramMb + ESTIMATED_RAM_MB
        if (asrModel.id == ModelSpecs.COHERE.id && totalRamMb <= 8192) {
            return "当前设备内存约 ${totalRamMb} MB，同时运行 ${asrModel.short}（约 ${asrModel.ramMb} MB）" +
                "与说话人分离（约 ${ESTIMATED_RAM_MB} MB，合计约 ${estimatedMb} MB）极易被系统回收，" +
                "建议切到 Canary / Qwen3-ASR 或在 12 GB 以上设备开启。"
        }
        val thresholdMb = totalRamMb * 0.65
        if (estimatedMb > thresholdMb) {
            return "启用说话人分离后，${asrModel.short} + 分离模型预计占用约 ${estimatedMb} MB 内存，" +
                "已超过设备总内存（${totalRamMb} MB）的 65%，可能引起卡顿或闪退，建议改用更轻量的模型。"
        }
        return null
    }
}

/**
 * 将时间轴上的说话人分离结果分配到已定稿的 [FinalLine] 列表（纯 Kotlin，零 Android 依赖）。
 */
object SpeakerAssigner {

    /**
     * 为每条定稿分配说话人标签（按首次出现顺序规范化为 `S1`、`S2`、`S3`…）。
     *
     * 规则：
     * 1. 若某条定稿与分离片段有时间重叠，按「同一 speaker 的重叠总时长」取最大值；
     *    仅当最大重叠时长占定稿时长比例 `>= minOverlapRatio` 时采用。
     * 2. 若某条定稿与所有分离片段都无重叠，回退到距离最近且 `<= maxGapSec` 的片段。
     * 3. 未匹配到任何说话人时保持该条原样不变，绝不篡改已有文本或其他字段。
     */
    fun assign(
        lines: List<FinalLine>,
        segments: List<DiarizationSegment>,
        minOverlapRatio: Double = 0.15,
        maxGapSec: Double = 0.5
    ): List<FinalLine> {
        if (lines.isEmpty()) return emptyList()
        val validSegments = segments.filter {
            !it.startSec.isNaN() && !it.endSec.isNaN() && it.endSec > it.startSec && it.speaker >= 0
        }
        if (validSegments.isEmpty()) return lines.toList()

        val labelMap = LinkedHashMap<Int, String>()
        val result = ArrayList<FinalLine>(lines.size)

        for (line in lines) {
            val rawSpeaker = matchSpeaker(line, validSegments, minOverlapRatio, maxGapSec)
            if (rawSpeaker == null) {
                result.add(line)
            } else {
                val label = labelMap.getOrPut(rawSpeaker) { "S${labelMap.size + 1}" }
                result.add(line.copy(speakerLabel = label))
            }
        }
        return result
    }

    /** 汇总各说话人的句数与总时长（按首次出现顺序排列）。 */
    fun summarize(lines: List<FinalLine>): List<SpeakerStats> {
        if (lines.isEmpty()) return emptyList()
        val counts = LinkedHashMap<String, Int>()
        val durations = LinkedHashMap<String, Double>()
        for (line in lines) {
            val label = line.speakerLabel.trim()
            if (label.isEmpty()) continue
            counts[label] = (counts[label] ?: 0) + 1
            val dur = if (!line.startSec.isNaN() && !line.endSec.isNaN()) {
                (line.endSec - line.startSec).coerceAtLeast(0.0)
            } else {
                0.0
            }
            durations[label] = (durations[label] ?: 0.0) + dur
        }
        return counts.keys.map { label ->
            SpeakerStats(
                label = label,
                utteranceCount = counts[label] ?: 0,
                totalSec = durations[label] ?: 0.0
            )
        }
    }

    private fun matchSpeaker(
        line: FinalLine,
        segments: List<DiarizationSegment>,
        minOverlapRatio: Double,
        maxGapSec: Double
    ): Int? {
        val lineStart = line.startSec
        val lineEnd = line.endSec
        if (lineStart.isNaN() || lineEnd.isNaN()) return null
        val lineDur = lineEnd - lineStart

        val overlapBySpeaker = LinkedHashMap<Int, Double>()
        val firstIndexBySpeaker = HashMap<Int, Int>()

        for ((idx, seg) in segments.withIndex()) {
            val ov = minOf(lineEnd, seg.endSec) - maxOf(lineStart, seg.startSec)
            if (ov > 0.0) {
                overlapBySpeaker[seg.speaker] = (overlapBySpeaker[seg.speaker] ?: 0.0) + ov
                firstIndexBySpeaker.putIfAbsent(seg.speaker, idx)
            }
        }

        if (overlapBySpeaker.isNotEmpty()) {
            if (lineDur <= 0.0) return null
            var bestSpeaker: Int? = null
            var bestOverlap = -1.0
            var bestFirstIdx = Int.MAX_VALUE
            for ((spk, ov) in overlapBySpeaker) {
                val firstIdx = firstIndexBySpeaker[spk] ?: Int.MAX_VALUE
                if (ov > bestOverlap || (ov == bestOverlap && firstIdx < bestFirstIdx)) {
                    bestSpeaker = spk
                    bestOverlap = ov
                    bestFirstIdx = firstIdx
                }
            }
            if (bestSpeaker != null && bestOverlap / lineDur >= minOverlapRatio) {
                return bestSpeaker
            }
            return null
        }

        var nearestSpeaker: Int? = null
        var minGap = Double.POSITIVE_INFINITY
        for (seg in segments) {
            val gap = maxOf(0.0, maxOf(lineStart - seg.endSec, seg.startSec - lineEnd))
            if (gap < minGap) {
                minGap = gap
                nearestSpeaker = seg.speaker
            }
        }
        return if (nearestSpeaker != null && minGap <= maxGapSec) nearestSpeaker else null
    }
}

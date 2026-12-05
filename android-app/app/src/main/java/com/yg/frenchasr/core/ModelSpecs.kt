package com.yg.frenchasr.core

import java.io.File

/**
 * 四大 ASR 模型的静态描述（与桌面端 MODELS 表一致）。
 * 模型不进 APK：放 getExternalFilesDir("models") 下，用户可 App 内下载或电脑 USB 拷入。
 */
data class ModelSpec(
    val id: String,
    val label: String,
    val short: String,
    val kind: ModelKind,
    val dirNames: List<String>,
    val required: List<String>,
    val packedMb: Int,
    val unpackedMb: Int,
    val ramMb: Int,
    val lockedLanguages: Boolean,
    val promptSupport: String,
    val note: String,
    /** 一句话特点：给完全不懂技术的朋友看，用来决定下哪个 */
    val tagline: String,
    /** 卡片上的短标签，如「最准」「锁语言」「3.5G」；平时就靠它扫一眼对比 */
    val tags: List<String> = emptyList()
) {
    val dirName: String get() = dirNames.first()

    /** 目录里该模型的必需文件是否齐全 */
    fun isComplete(dir: File?): Boolean {
        if (dir == null || !dir.isDirectory) return false
        return required.all { name ->
            val f = File(dir, name)
            // 目录类条目（如 tokenizer/）只要求存在，文件类要求非空
            if (f.isDirectory) true else f.exists() && f.length() > 0
        }
    }

    fun resolve(modelsRoot: File): File? {
        for (name in dirNames) {
            val d = File(modelsRoot, name)
            if (isComplete(d)) return d
        }
        return null
    }

    /** 体积文本：压缩包 / 解压 */
    fun sizeText(): String = "压缩 $packedMb MB / 解压 ~$unpackedMb MB · 内存 ~${(ramMb / 1000.0).toInt()}GB"

    /** 口语化内存提示 */
    fun ramText(): String =
        if (ramMb >= 1000) String.format("占用内存约 %.1f GB", ramMb / 1000.0) else "占用内存约 $ramMb MB"

    /** 收起状态只看这一行：体积 / 内存 / 能不能锁语言 */
    fun summaryText(): String {
        val size = if (packedMb >= 1000) String.format("%.1f GB", packedMb / 1000.0) else "$packedMb MB"
        val ram = if (ramMb >= 1000) String.format("%.1f GB 内存", ramMb / 1000.0) else "$ramMb MB 内存"
        val lang = if (lockedLanguages) "可锁语言" else "自动识别语种"
        return "$size · $ram · $lang"
    }

    /** 语言锁 + 提示词能力，一行说清 */
    fun abilityText(): String {
        val lang = if (lockedLanguages) "可锁定语言" else "不支持锁定语言（自动判断语种）"
        val prompt = when (promptSupport) {
            "full" -> "支持本地提示词热词"
            "partial" -> "部分支持提示词（改热词需重载）"
            else -> "不支持提示词热词"
        }
        return "$lang · $prompt"
    }

    fun promptText(): String = when (promptSupport) {
        "full" -> "本地提示词：完全支持（热词即时生效）"
        "partial" -> "本地提示词：部分支持（热词需重建模型）"
        else -> "本地提示词：不支持（仅用于云端纠错）"
    }
}

object ModelSpecs {

    val CANARY = ModelSpec(
        id = "canary-180m",
        label = "NVIDIA Canary 180M Flash INT8",
        short = "Canary",
        kind = ModelKind.CANARY,
        dirNames = listOf("sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8"),
        required = listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"),
        packedMb = 147,
        unpackedMb = 200,
        ramMb = 480,
        lockedLanguages = true,
        promptSupport = "none",
        note = "四语（法 / 英 / 西 / 德）可锁定；体积只有 Cohere 的 1/11，准确度略低一档",
        tagline = "最省：147 MB、内存约 480 MB，法语能锁定语种；出门随手记、长时间录音都扛得住",
        tags = listOf("最省", "锁语言", "480MB")
    )

    val QWEN = ModelSpec(
        id = "qwen3-asr",
        label = "Qwen3-ASR 0.6B INT8",
        short = "Qwen3-ASR",
        kind = ModelKind.QWEN,
        dirNames = listOf("sherpa-onnx-qwen3-asr-1.7B-int8", "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25"),
        required = listOf("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer"),
        packedMb = 838,
        unpackedMb = 900,
        ramMb = 1700,
        lockedLanguages = false,
        promptSupport = "full",
        note = "支持本地热词提示词；放入 1.7B 文件可自动识别为大模型",
        tagline = "认术语：把会议里的专业词写进提示词就能被读对，热词改完立即生效；速度中上",
        tags = listOf("术语", "1.7GB")
    )

    val WHISPER = ModelSpec(
        id = "whisper-turbo",
        label = "Whisper Large-v3-Turbo INT8",
        short = "Whisper",
        kind = ModelKind.WHISPER,
        dirNames = listOf("sherpa-onnx-whisper-turbo"),
        required = listOf("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"),
        packedMb = 538,
        unpackedMb = 680,
        ramMb = 1700,
        lockedLanguages = true,
        promptSupport = "none",
        note = "支持锁定语言或自动检测；速度较慢，适合定稿",
        tagline = "最稳但最慢：能锁定语种也能自动检测，约 1 倍实时，适合事后整理录音",
        tags = listOf("最稳", "锁语言", "1.7GB")
    )

    val COHERE = ModelSpec(
        id = "cohere-2b",
        label = "Cohere Transcribe 2B INT8",
        short = "Cohere",
        kind = ModelKind.COHERE,
        dirNames = listOf("sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01"),
        required = listOf("encoder.int8.onnx", "encoder.int8.onnx.data", "decoder.int8.onnx", "tokens.txt"),
        packedMb = 1621,
        unpackedMb = 2900,
        ramMb = 3500,
        lockedLanguages = true,
        promptSupport = "none",
        note = "法语最强，必须指定语言；内存占用大，建议 12GB 以上机型",
        tagline = "法语最准：2B 大模型，适合正式会议与术语多的场合；占内存大，8GB 手机慎用",
        tags = listOf("最准", "锁语言", "3.5GB")
    )

    val all: List<ModelSpec> = listOf(COHERE, WHISPER, QWEN, CANARY)

    val DEFAULT_ID = "cohere-2b"

    fun byId(id: String?): ModelSpec = all.firstOrNull { it.id == id } ?: byIdOrNull(DEFAULT_ID)!!
    fun byIdOrNull(id: String?): ModelSpec? = all.firstOrNull { it.id == id }

    fun installed(modelsRoot: File): List<ModelSpec> = all.filter { it.resolve(modelsRoot) != null }

    fun isInstalled(modelsRoot: File, id: String): Boolean = byIdOrNull(id)?.resolve(modelsRoot) != null

    /** 语言锁支持情况 */
    fun lockSupported(id: String): Boolean = byIdOrNull(id)?.lockedLanguages ?: false
}

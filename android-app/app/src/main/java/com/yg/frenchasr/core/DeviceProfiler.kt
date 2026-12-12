package com.yg.frenchasr.core

import java.util.Locale

/**
 * 手机硬件体检快照（纯数据，不依赖任何 Android 类，便于 JVM 单元测试）。
 *
 * 注意：Android 上报的物理内存通常略小于宣传值（例如 12GB 机型实际约 11.2GB，8GB 机型约 7.4GB），
 * [DeviceProfiler.nominalRamGb] 会自动按常见档位归整，避免把 12GB 旗舰误判成 8GB。
 */
data class DeviceSpecs(
    val totalRamMb: Long,
    val availRamMb: Long,
    val freeStorageMb: Long,
    val cpuCores: Int,
    val maxCpuMhz: Int = 0,
    val isArm64: Boolean = true,
    val socModel: String = "",
    val deviceModel: String = "",
    val sdkInt: Int = 31
)

/** 设备综合性能分级（与国内网盘三档离线包一一对应） */
enum class DeviceTier(val code: String, val label: String, val tagline: String) {
    S_FLAGSHIP("S", "S 旗舰档", "旗舰配置 · 全模型流畅运行"),
    A_MAINSTREAM("A", "A 主力档", "主流性能 · 推荐均衡多语热词包"),
    B_LIGHTWEIGHT("B", "B 轻量档", "省电稳跑 · 推荐轻量省电包"),
    C_MINIMAL("C", "C 极简档", "内存或空间偏紧 · 建议仅装轻量单包")
}

/** 单个模型在当前手机上的适配等级 */
enum class ModelFit(val badge: String, val priority: Int) {
    RECOMMENDED("本机推荐", 0),
    COMPATIBLE("流畅运行", 1),
    TIGHT("内存偏紧", 2),
    NOT_RECOMMENDED("不建议", 3)
}

data class ModelFitInfo(
    val modelId: String,
    val fit: ModelFit,
    val reason: String
)

/** 与国内发行网盘包名严格对齐的推荐结果（方便用户在网盘直接找到对应 .yubipack） */
data class RecommendedPack(
    val packId: String,
    val fileName: String,
    val title: String,
    val altFileName: String? = null,
    val reason: String
)

/** 导入离线模型包前的设备预检结论 */
data class PackFitResult(
    val canImport: Boolean,
    val severity: Severity,
    val message: String
) {
    enum class Severity { OK, WARN, BLOCK }
}

data class DeviceReport(
    val specs: DeviceSpecs,
    val nominalRamGb: Int,
    val tier: DeviceTier,
    val socTierLabel: String,
    val recommendedThreads: Int,
    val recommendedAsrModelId: String,
    val recommendedPreset: OnboardingPreset,
    val recommendedPack: RecommendedPack,
    val modelFits: Map<String, ModelFitInfo>,
    val warnings: List<String>
) {
    fun fitOf(modelId: String): ModelFitInfo? = modelFits[modelId]

    /** 单行摘要：放到引导页和模型管理页顶部 */
    fun summaryLine(): String {
        val ramText = if (nominalRamGb > 0) "${nominalRamGb}GB 内存" else "未知内存"
        val storageGb = specs.freeStorageMb / 1024.0
        val storageText = String.format(Locale.US, "剩余 %.1fGB", storageGb)
        return "$ramText · $storageText · $socTierLabel → ${tier.label}"
    }

    /** 评价用户准备导入的某个离线包是否适合本机 */
    fun evaluatePack(minRamGb: Int, requiredStorageMb: Long): PackFitResult {
        if (!specs.isArm64) {
            return PackFitResult(
                canImport = false,
                severity = PackFitResult.Severity.BLOCK,
                message = "当前设备不是 64 位架构（arm64-v8a），无法运行本地离线语音引擎。"
            )
        }
        // 预留至少 300MB 缓冲，防止把手机存储写爆导致系统卡死
        val needWithMarginMb = (requiredStorageMb * 1.25).toLong() + 300L
        if (specs.freeStorageMb > 0 && specs.freeStorageMb < needWithMarginMb) {
            return PackFitResult(
                canImport = false,
                severity = PackFitResult.Severity.BLOCK,
                message = "手机剩余空间不足：当前仅剩 ${formatMb(specs.freeStorageMb)}，导入解压建议至少预留 ${formatMb(needWithMarginMb)}，请先清理空间后再导入。"
            )
        }
        if (minRamGb > 0 && nominalRamGb in 1 until minRamGb) {
            return PackFitResult(
                canImport = true,
                severity = PackFitResult.Severity.WARN,
                message = "该模型包建议 ${minRamGb}GB 以上内存，本机为 ${nominalRamGb}GB，运行大模型时可能出现卡顿或闪退。您仍可继续导入，但更推荐使用「${recommendedPack.fileName}」。"
            )
        }
        return PackFitResult(
            canImport = true,
            severity = PackFitResult.Severity.OK,
            message = "本机配置（${nominalRamGb}GB 内存 / 剩余 ${formatMb(specs.freeStorageMb)}）完全满足该模型包要求。"
        )
    }

    private fun formatMb(mb: Long): String =
        if (mb >= 1024L) String.format(Locale.US, "%.1f GB", mb / 1024.0) else "$mb MB"
}

/**
 * 手机性能评估与模型包推荐引擎（纯 Kotlin，可单测）。
 *
 * 规则来源：项目真机实测基准（Cohere 2B 常驻 ~3.5GB，Qwen/Whisper ~1.7GB，Canary ~480MB，Zipformer ~350MB，
 * OPUS-MT ~600MB），综合真实物理 RAM、可用存储、SoC 档位与核心数，自动推荐最稳的离线包。
 */
object DeviceProfiler {

    const val PACK_TIER_A = "A档_轻量省电包_6G以上手机适用.yubipack"
    const val PACK_TIER_B = "B档_均衡主力包_8G以上手机推荐.yubipack"
    const val PACK_TIER_C = "C档_旗舰精听包_12G以上旗舰专享.yubipack"
    const val PACK_SINGLE_CANARY = "单包_Canary轻量法欧语.yubipack"
    const val PACK_SINGLE_ZIPFORMER = "单包_Zipformer中英流式.yubipack"

    /** 把 Android 上报的物理内存 MB 归整到常见标称 GB 档位（避免 11.2GB 被当成 8GB） */
    fun nominalRamGb(totalRamMb: Long): Int = when {
        totalRamMb <= 0L -> 0
        totalRamMb >= 21000L -> 24
        totalRamMb >= 14000L -> 16
        totalRamMb >= 10200L -> 12
        totalRamMb >= 6600L -> 8
        totalRamMb >= 4700L -> 6
        totalRamMb >= 3000L -> 4
        else -> 3
    }

    /** 识别芯片档位：2=旗舰，1=中高端，0=入门/未知 */
    fun socScore(socModel: String, cpuCores: Int, maxCpuMhz: Int): Pair<Int, String> {
        val norm = socModel.trim().uppercase(Locale.US)
        val flagshipHints = listOf(
            "SM8750", "SM8650", "SM8550", "SM8475", "SM8450", "SM8350",
            "8 ELITE", "8 GEN 4", "8 GEN 3", "8 GEN 2", "8 GEN 1", "8+ GEN",
            "MT6991", "MT6989", "MT6985", "MT6983", "DIMENSITY 9400", "DIMENSITY 9300", "DIMENSITY 9200",
            "KIRIN 9020", "KIRIN 9010", "KIRIN 9000", "TENSOR G4", "TENSOR G3", "EXYNOS 2400",
            "SUN", "PINEAPPLE", "KALAMA", "TARO"
        )
        val upperMidHints = listOf(
            "SM8635", "SM7675", "SM7550", "SM7475", "SM7450", "SM8250",
            "8S GEN", "7+ GEN", "7 GEN 3", "870",
            "MT6897", "MT6896", "MT6895", "DIMENSITY 8400", "DIMENSITY 8300", "DIMENSITY 8200", "DIMENSITY 8100",
            "KIRIN 8000"
        )
        if (flagshipHints.any { it in norm } || (cpuCores >= 8 && maxCpuMhz >= 2900)) {
            return 2 to "旗舰芯片"
        }
        if (upperMidHints.any { it in norm } || (cpuCores >= 8 && maxCpuMhz >= 2400)) {
            return 1 to "中高端芯片"
        }
        return 0 to if (cpuCores >= 8) "常规八核" else "入门处理器"
    }

    fun analyze(specs: DeviceSpecs): DeviceReport {
        val ramGb = nominalRamGb(specs.totalRamMb)
        val (socLevel, socLabel) = socScore(specs.socModel, specs.cpuCores, specs.maxCpuMhz)
        val warnings = ArrayList<String>()

        if (!specs.isArm64) {
            warnings += "检测到非 64 位架构，本软件仅支持 Android arm64-v8a 机型。"
        }
        if (specs.freeStorageMb in 1..1500) {
            warnings += "手机剩余空间不足 1.5 GB，请先清理相册或缓存后再导入模型包。"
        }
        if (ramGb in 1..4) {
            warnings += "本机内存偏小（${ramGb}GB），请只安装轻量单包并关闭其他后台应用。"
        }

        // 综合评定设备档位（同时受 RAM 与剩余存储约束）
        val tier = when {
            !specs.isArm64 || ramGb <= 4 || (specs.freeStorageMb in 1..1200) -> DeviceTier.C_MINIMAL
            ramGb >= 12 && (socLevel >= 1 || specs.cpuCores >= 8) && specs.freeStorageMb >= 5500 -> DeviceTier.S_FLAGSHIP
            ramGb >= 8 && specs.freeStorageMb >= 2500 -> DeviceTier.A_MAINSTREAM
            else -> DeviceTier.B_LIGHTWEIGHT
        }

        val recommendedThreads = when {
            specs.cpuCores <= 4 -> 2
            tier == DeviceTier.C_MINIMAL -> 2
            else -> 4
        }

        val recommendedPack = when (tier) {
            DeviceTier.S_FLAGSHIP -> RecommendedPack(
                packId = "cn-tier-c-flagship",
                fileName = PACK_TIER_C,
                title = "C档·旗舰精听包",
                altFileName = PACK_TIER_B,
                reason = "本机 ${ramGb}GB 大内存且空间充足，可直接上 Cohere-2B 旗舰精度（如需日常中法双语热词也可配合 B 档包）。"
            )
            DeviceTier.A_MAINSTREAM -> RecommendedPack(
                packId = "cn-tier-b-balanced",
                fileName = PACK_TIER_B,
                title = "B档·均衡主力包",
                altFileName = PACK_TIER_A,
                reason = "本机 ${ramGb}GB 内存最适合 Qwen3-ASR 多语热词 + OPUS 法中离线翻译，速度与准确度兼顾，不杀后台。"
            )
            DeviceTier.B_LIGHTWEIGHT -> RecommendedPack(
                packId = "cn-tier-a-light",
                fileName = PACK_TIER_A,
                title = "A档·轻量省电包",
                altFileName = PACK_SINGLE_CANARY,
                reason = "本机 ${ramGb}GB 内存（或剩余空间有限），推荐轻量省电组合（Canary 法欧语 + Zipformer 中英流式 + OPUS 翻译），流畅不卡顿。"
            )
            DeviceTier.C_MINIMAL -> RecommendedPack(
                packId = "cn-single-canary",
                fileName = PACK_SINGLE_CANARY,
                title = "单包·Canary轻量法欧语",
                altFileName = PACK_SINGLE_ZIPFORMER,
                reason = "本机内存或可用存储吃紧，建议只导入 150MB 级轻量单包（法/欧语选 Canary，中英流式选 Zipformer）。"
            )
        }

        val recommendedAsrId = when (tier) {
            DeviceTier.S_FLAGSHIP -> ModelSpecs.COHERE.id
            DeviceTier.A_MAINSTREAM -> ModelSpecs.QWEN.id
            DeviceTier.B_LIGHTWEIGHT, DeviceTier.C_MINIMAL -> ModelSpecs.CANARY.id
        }

        val recommendedPreset = when (tier) {
            DeviceTier.S_FLAGSHIP, DeviceTier.A_MAINSTREAM -> OnboardingPreset.BILINGUAL_ZH_FR
            DeviceTier.B_LIGHTWEIGHT, DeviceTier.C_MINIMAL -> OnboardingPreset.LIGHTWEIGHT_FR
        }

        val fits = LinkedHashMap<String, ModelFitInfo>()
        for (spec in ModelSpecs.all) {
            fits[spec.id] = evaluateModel(spec, specs, ramGb, socLevel, tier)
        }

        return DeviceReport(
            specs = specs,
            nominalRamGb = ramGb,
            tier = tier,
            socTierLabel = socLabel,
            recommendedThreads = recommendedThreads,
            recommendedAsrModelId = recommendedAsrId,
            recommendedPreset = recommendedPreset,
            recommendedPack = recommendedPack,
            modelFits = fits,
            warnings = warnings
        )
    }

    private fun evaluateModel(
        spec: ModelSpec,
        specs: DeviceSpecs,
        ramGb: Int,
        socLevel: Int,
        tier: DeviceTier
    ): ModelFitInfo {
        if (!specs.isArm64) {
            return ModelFitInfo(spec.id, ModelFit.NOT_RECOMMENDED, "非 64 位架构不支持")
        }
        // 解压需要压缩包 + 解压目录的冗余空间
        val needStorageMb = (spec.unpackedMb * 1.3).toLong() + 300L
        if (specs.freeStorageMb in 1 until needStorageMb) {
            return ModelFitInfo(
                spec.id,
                ModelFit.NOT_RECOMMENDED,
                "剩余空间不足（建议至少 ${needStorageMb / 1024 + 1}GB）"
            )
        }
        return when (spec.id) {
            ModelSpecs.COHERE.id -> when {
                ramGb >= 12 && socLevel >= 1 ->
                    ModelFitInfo(spec.id, ModelFit.RECOMMENDED, "旗舰大内存，法语/14语最高精度")
                ramGb >= 12 ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "内存够用，长句识别略慢于旗舰芯片")
                ramGb >= 8 ->
                    ModelFitInfo(spec.id, ModelFit.TIGHT, "常驻约 3.5GB，8GB 手机切后台易被杀")
                else ->
                    ModelFitInfo(spec.id, ModelFit.NOT_RECOMMENDED, "常驻约 3.5GB，当前内存极易闪退")
            }

            ModelSpecs.QWEN.id -> when {
                tier == DeviceTier.A_MAINSTREAM ->
                    ModelFitInfo(spec.id, ModelFit.RECOMMENDED, "8GB 主力机首选，多语自动+热词增强")
                ramGb >= 8 ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "流畅运行，支持专业术语热词")
                ramGb >= 6 ->
                    ModelFitInfo(spec.id, ModelFit.TIGHT, "常驻约 1.7GB，6GB 手机请先清后台")
                else ->
                    ModelFitInfo(spec.id, ModelFit.NOT_RECOMMENDED, "内存不足，建议改用轻量档")
            }

            ModelSpecs.WHISPER.id -> when {
                ramGb >= 12 && socLevel >= 2 ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "99 语种通用，适合事后导入音频精修")
                ramGb >= 8 ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "实时较慢，适合导入录音文件离线转写")
                ramGb >= 6 ->
                    ModelFitInfo(spec.id, ModelFit.TIGHT, "占用约 1.7GB 内存，仅建议事后慢速精修")
                else ->
                    ModelFitInfo(spec.id, ModelFit.NOT_RECOMMENDED, "内存偏小，不建议安装")
            }

            ModelSpecs.CANARY.id -> when {
                tier == DeviceTier.B_LIGHTWEIGHT || tier == DeviceTier.C_MINIMAL ->
                    ModelFitInfo(spec.id, ModelFit.RECOMMENDED, "仅 147MB 极省内存，法/英/西/德稳跑")
                else ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "轻量省电备选，出门长时间录音很稳")
            }

            ModelSpecs.ZIPFORMER_STREAM.id -> when {
                tier == DeviceTier.B_LIGHTWEIGHT || tier == DeviceTier.C_MINIMAL ->
                    ModelFitInfo(spec.id, ModelFit.RECOMMENDED, "中英流式仅占 350MB，0.2 秒极速出字")
                else ->
                    ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "中英双语超低延迟流式识别")
            }

            else -> ModelFitInfo(spec.id, ModelFit.COMPATIBLE, "可按需使用")
        }
    }
}

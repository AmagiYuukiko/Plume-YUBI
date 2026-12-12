package com.yg.frenchasr.core

/**
 * 语音识别四档（按模型真实特性命名，屏蔽晦涩的底层架构名）：
 *  - [LIGHT] 轻量：Canary-180M（147 MB，极省内存，法/英/西/德四语锁定）
 *  - [MULTILINGUAL] 多语：Qwen3-ASR（838 MB，多语自动检测 + 热词术语增强）
 *  - [PRECISION] 精听：Cohere-2B（1.6 GB，端侧大模型 14 语高精锁定转写）
 *  - [CLOUD] 云端：Gemini Audio（联网线上识别，零本地模型占用，多语自动检测）
 */
enum class AsrTier(val index: Int, val label: String) {
    LIGHT(0, "轻量"),
    MULTILINGUAL(1, "多语"),
    PRECISION(2, "精听"),
    CLOUD(3, "云端");

    companion object {
        fun fromIndex(index: Int): AsrTier = when (index.coerceIn(0, entries.lastIndex)) {
            0 -> LIGHT
            1 -> MULTILINGUAL
            2 -> PRECISION
            else -> CLOUD
        }
    }
}

/**
 * 翻译三档（按引擎真实能力命名）：
 *  - [FAST_CLOUD] 速译：Google 免费云端（免配 Key，全语种即时快译）
 *  - [OFFLINE] 离线：本地 NLLB（纯离线端侧翻译，文字不出设备）
 *  - [AI_POLISH] 精译：Gemini AI（结合上下文纠错与语义润色）
 */
enum class TranslateTier(val index: Int, val label: String) {
    FAST_CLOUD(0, "速译"),
    OFFLINE(1, "离线"),
    AI_POLISH(2, "精译");

    companion object {
        fun fromIndex(index: Int): TranslateTier = when (index.coerceIn(0, entries.lastIndex)) {
            0 -> FAST_CLOUD
            1 -> OFFLINE
            else -> AI_POLISH
        }
    }
}

object TierPreset {

    val ASR_LABELS: List<String> = AsrTier.entries.map { it.label }
    val TRANSLATE_LABELS: List<String> = TranslateTier.entries.map { it.label }

    // ────────────────────────── 语音识别四档 ──────────────────────────

    /** 语音识别四档对应的默认模型 ID */
    fun asrModelId(tier: AsrTier): String = when (tier) {
        AsrTier.LIGHT -> ModelSpecs.CANARY.id
        AsrTier.MULTILINGUAL -> ModelSpecs.QWEN.id
        AsrTier.PRECISION -> ModelSpecs.COHERE.id
        AsrTier.CLOUD -> ModelSpecs.CLOUD_GEMINI.id
    }

    /** 根据当前 modelId 反推对应的识别档位（Whisper / Zipformer 归入多语档） */
    fun asrTierOf(modelId: String): AsrTier = when (modelId) {
        ModelSpecs.CANARY.id -> AsrTier.LIGHT
        ModelSpecs.COHERE.id -> AsrTier.PRECISION
        ModelSpecs.CLOUD_GEMINI.id -> AsrTier.CLOUD
        else -> AsrTier.MULTILINGUAL
    }

    fun asrTitle(tier: AsrTier): String = when (tier) {
        AsrTier.LIGHT -> "轻量离线"
        AsrTier.MULTILINGUAL -> "多语自动"
        AsrTier.PRECISION -> "端侧精听"
        AsrTier.CLOUD -> "云端识别"
    }

    fun asrDescription(tier: AsrTier): String = when (tier) {
        AsrTier.LIGHT -> "轻巧省电（约 147 MB），仅支持法/英/西/德四语锁定"
        AsrTier.MULTILINGUAL -> "多语自动辨别 + 热词增强（约 838 MB），免手动切语种"
        AsrTier.PRECISION -> "离线大模型高精转写（约 1.6 GB），14 语锁定，需较大内存"
        AsrTier.CLOUD -> "联网线上多语自动识别，零本地存储占用（需联网与 API Key）"
    }

    // ────────────────────────── 翻译三档 ──────────────────────────

    /** 翻译三档对应的默认翻译引擎 ID */
    fun translateEngineId(tier: TranslateTier): String = when (tier) {
        TranslateTier.FAST_CLOUD -> FreeTranslateParse.GOOGLE
        TranslateTier.OFFLINE -> FreeTranslateParse.LOCAL_NLLB
        TranslateTier.AI_POLISH -> FreeTranslateParse.GEMINI
    }

    /** 根据当前 translateEngine 反推对应的翻译档位 */
    fun translateTierOf(engineId: String?): TranslateTier = when (FreeTranslateParse.normalize(engineId)) {
        FreeTranslateParse.GOOGLE, FreeTranslateParse.MYMEMORY -> TranslateTier.FAST_CLOUD
        FreeTranslateParse.LOCAL_NLLB, FreeTranslateParse.LOCAL_OPUS -> TranslateTier.OFFLINE
        else -> TranslateTier.AI_POLISH
    }

    fun translateTitle(tier: TranslateTier): String = when (tier) {
        TranslateTier.FAST_CLOUD -> "云端速译"
        TranslateTier.OFFLINE -> "本地离线"
        TranslateTier.AI_POLISH -> "AI 精译"
    }

    fun translateDescription(tier: TranslateTier): String = when (tier) {
        TranslateTier.FAST_CLOUD -> "免费联网快译、免配 Key，支持全部语种即时双向互译"
        TranslateTier.OFFLINE -> "纯离线端侧双向翻译，文字不出设备、保护隐私"
        TranslateTier.AI_POLISH -> "结合上下文纠错与语义润色，译文最自然（需联网与 API Key）"
    }
}

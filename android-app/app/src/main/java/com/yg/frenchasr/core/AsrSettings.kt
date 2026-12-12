package com.yg.frenchasr.core

/** 全部可调参数（与桌面端工作台 /api/config 对齐），序列化用 MiniJson，便于单元测试 */
data class AsrSettings(
    val modelId: String = ModelSpecs.DEFAULT_ID,
    val threads: Int = 4,
    val rollingPreview: Boolean = true,
    val previewIntervalMs: Int = 500,
    val minPreviewSec: Double = 0.5,
    val vadThreshold: Float = 0.5f,
    val vadMinSilence: Float = 0.4f,
    val vadMinSpeech: Float = 0.25f,
    val vadMaxSpeech: Float = 15f,
    val languageLock: Boolean = true,
    val language: String = "fr",
    val prompt: String = "",
    /**
     * 是否在定稿后自动翻译。
     * 默认 false：产品卖点是「纯离线」，默认就该是「只转写、不往任何服务商发文字」，
     * 想要译文自己开（云端引擎首次开启还会弹一次隐私确认，见 MainActivity）。
     */
    val autoTranslate: Boolean = false,
    val targetLang: String = "zh",
    val translateEngine: String = FreeTranslateParse.GEMINI,
    val geminiModel: String = Gemini.DEFAULT_MODEL,
    val contextSentences: Int = 4,
    val proxyUrl: String = "",
    /** 双语双向对话：A 侧 / B 侧各自一种语言，识别后自动互译 */
    val bilingualMode: Boolean = false,
    val bilingualLangA: String = "zh",
    val bilingualLangB: String = "fr",
    /** 说话人分离（Speaker Diarization）：0 = 按阈值自动聚类，2..8 = 固定说话人数 */
    val diarizationEnabled: Boolean = false,
    val diarizationNumClusters: Int = 0,
    val diarizationThreshold: Float = 0.5f
) {
    val model: ModelSpec get() = ModelSpecs.byId(modelId)
    val kind: ModelKind get() = model.kind
    val langDecision: LangDecision get() = LangPolicy.effective(kind, languageLock, language)
    val engineLanguage: String get() = langDecision.language
    val hotwords: String get() = Hotwords.extract(prompt)
    val bilingualConfig: BilingualConfig
        get() = BilingualConfig(bilingualMode, bilingualLangA, bilingualLangB)

    fun sanitized(): AsrSettings {
        val id = if (ModelSpecs.byIdOrNull(modelId) != null) modelId else ModelSpecs.DEFAULT_ID
        val th = listOf(1, 2, 4, 6, 8).minByOrNull { Math.abs(it - threads) } ?: 4
        val lang = if (language in LangPolicy.COHERE_LANGS) language else "fr"
        // 双语对：双语种都必须在支持列表内，且不能撞成同一种语言
        val biA = if (bilingualLangA in LangPolicy.COHERE_LANGS) bilingualLangA else "zh"
        val rawB = if (bilingualLangB in LangPolicy.COHERE_LANGS) bilingualLangB else "fr"
        val biB = if (rawB == biA) { if (biA == "fr") "zh" else "fr" } else rawB
        val clusters = if (diarizationNumClusters <= 0) 0 else diarizationNumClusters.coerceIn(2, 8)
        val threshold = if (diarizationThreshold.isNaN()) 0.5f else diarizationThreshold.coerceIn(0.2f, 0.9f)
        return copy(
            modelId = id,
            threads = th,
            previewIntervalMs = previewIntervalMs.coerceIn(200, 1500),
            minPreviewSec = minPreviewSec.coerceIn(0.2, 3.0),
            vadThreshold = vadThreshold.coerceIn(0.1f, 0.9f),
            vadMinSilence = vadMinSilence.coerceIn(0.2f, 1.5f),
            vadMinSpeech = vadMinSpeech.coerceIn(0.1f, 1.0f),
            vadMaxSpeech = vadMaxSpeech.coerceIn(5f, 25f),
            language = lang,
            prompt = prompt.take(4000),
            targetLang = if (targetLang in Gemini.TARGETS) targetLang else "zh",
            translateEngine = FreeTranslateParse.normalize(translateEngine),
            geminiModel = geminiModel.take(60).ifBlank { Gemini.DEFAULT_MODEL },
            contextSentences = contextSentences.coerceIn(0, 10),
            proxyUrl = proxyUrl.take(200),
            bilingualLangA = biA,
            bilingualLangB = biB,
            diarizationNumClusters = clusters,
            diarizationThreshold = threshold
        )
    }

    fun toJson(): String = MiniJson.stringify(
        mapOf(
            "modelId" to modelId, "threads" to threads, "rollingPreview" to rollingPreview,
            "previewIntervalMs" to previewIntervalMs, "minPreviewSec" to minPreviewSec,
            "vadThreshold" to vadThreshold.toDouble(), "vadMinSilence" to vadMinSilence.toDouble(),
            "vadMinSpeech" to vadMinSpeech.toDouble(), "vadMaxSpeech" to vadMaxSpeech.toDouble(),
            "languageLock" to languageLock, "language" to language, "prompt" to prompt,
            "autoTranslate" to autoTranslate, "targetLang" to targetLang, "geminiModel" to geminiModel,
            "translateEngine" to translateEngine,
            "contextSentences" to contextSentences, "proxyUrl" to proxyUrl,
            "bilingualMode" to bilingualMode, "bilingualLangA" to bilingualLangA,
            "bilingualLangB" to bilingualLangB,
            "diarizationEnabled" to diarizationEnabled,
            "diarizationNumClusters" to diarizationNumClusters,
            "diarizationThreshold" to diarizationThreshold.toDouble()
        )
    )

    companion object {
        fun fromJson(json: String?): AsrSettings {
            if (json.isNullOrBlank()) return AsrSettings()
            val o = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return AsrSettings()
            fun s(k: String, d: String) = (o[k] as? String) ?: d
            fun b(k: String, d: Boolean) = (o[k] as? Boolean) ?: d
            fun i(k: String, d: Int) = (o[k] as? Double)?.toInt() ?: (o[k] as? String)?.toIntOrNull() ?: d
            fun f(k: String, d: Float) = (o[k] as? Double)?.toFloat() ?: d
            return AsrSettings(
                modelId = s("modelId", ModelSpecs.DEFAULT_ID),
                threads = i("threads", 4),
                rollingPreview = b("rollingPreview", true),
                previewIntervalMs = i("previewIntervalMs", 500),
                minPreviewSec = f("minPreviewSec", 0.5f).toDouble(),
                vadThreshold = f("vadThreshold", 0.5f),
                vadMinSilence = f("vadMinSilence", 0.4f),
                vadMinSpeech = f("vadMinSpeech", 0.25f),
                vadMaxSpeech = f("vadMaxSpeech", 15f),
                languageLock = b("languageLock", true),
                language = s("language", "fr"),
                prompt = s("prompt", ""),
                autoTranslate = b("autoTranslate", false),
                targetLang = s("targetLang", "zh"),
                translateEngine = s("translateEngine", FreeTranslateParse.GEMINI),
                geminiModel = s("geminiModel", Gemini.DEFAULT_MODEL),
                contextSentences = i("contextSentences", 4),
                proxyUrl = s("proxyUrl", ""),
                bilingualMode = b("bilingualMode", false),
                bilingualLangA = s("bilingualLangA", "zh"),
                bilingualLangB = s("bilingualLangB", "fr"),
                diarizationEnabled = b("diarizationEnabled", false),
                diarizationNumClusters = i("diarizationNumClusters", 0),
                diarizationThreshold = f("diarizationThreshold", 0.5f)
            ).sanitized()
        }
    }
}

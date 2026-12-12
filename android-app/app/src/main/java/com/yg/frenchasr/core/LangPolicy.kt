package com.yg.frenchasr.core

enum class ModelKind { COHERE, WHISPER, CANARY, QWEN, ZIPFORMER_STREAM, CLOUD }

/** 一次推理真正要传给引擎的语言参数 */
data class LangDecision(
    val language: String,
    val note: String,
    val lockSupported: Boolean,
    val effectiveForEngine: Boolean
)

/**
 * 语言锁规则（与桌面端 effective_language 一致）：
 *  - Cohere：原生必须指定语言，恒锁定，忽略开关；
 *  - Whisper：开关打开→锁定到所选语言，关闭→自动检测；
 *  - Canary：四语（法/英/西/德）构建期锁定，不支持自动检测；
 *  - Qwen3：原生自动检测，开关无效；
 *  - Zipformer 流式：中/英双语在线流式模型，原生自动检测，不支持锁语言。
 */
object LangPolicy {

    val COHERE_LANGS: List<String> = listOf(
        "fr", "en", "zh", "de", "es", "it", "pt", "nl", "pl", "el", "ja", "ko", "vi", "ar"
    )

    /** Canary 只认这四种 */
    val CANARY_LANGS: List<String> = listOf("fr", "en", "es", "de")

    val QUICK: List<String> = listOf("fr", "en", "zh")

    /** 当前模型可选的语言；空表示该模型不支持锁语言 */
    fun langsFor(kind: ModelKind): List<String> = when (kind) {
        ModelKind.COHERE -> COHERE_LANGS
        ModelKind.WHISPER -> COHERE_LANGS
        ModelKind.CANARY -> CANARY_LANGS
        ModelKind.QWEN, ModelKind.ZIPFORMER_STREAM, ModelKind.CLOUD -> emptyList()
    }

    /** 快捷 chip：跟模型支持的语言取交集，不够三条就用模型自己的前两个 */
    fun quickFor(kind: ModelKind): List<String> {
        val langs = langsFor(kind)
        if (langs.isEmpty()) return emptyList()
        val hit = QUICK.filter { it in langs }
        return if (hit.size >= 2) hit else langs.take(2)
    }

    fun label(code: String): String = when (code) {
        "fr" -> "法语 fr"
        "en" -> "英语 en"
        "zh" -> "中文 zh"
        "de" -> "德语 de"
        "es" -> "西语 es"
        "it" -> "意语 it"
        "pt" -> "葡语 pt"
        "nl" -> "荷语 nl"
        "pl" -> "波语 pl"
        "el" -> "希腊 el"
        "ja" -> "日语 ja"
        "ko" -> "韩语 ko"
        "vi" -> "越语 vi"
        "ar" -> "阿语 ar"
        else -> code
    }

    fun lockSupported(kind: ModelKind): Boolean = when (kind) {
        ModelKind.COHERE, ModelKind.WHISPER, ModelKind.CANARY -> true
        ModelKind.QWEN, ModelKind.ZIPFORMER_STREAM, ModelKind.CLOUD -> false
    }

    fun effective(kind: ModelKind, lock: Boolean, language: String): LangDecision {
        val lang = language.ifBlank { "fr" }
        return when (kind) {
            ModelKind.COHERE -> LangDecision(
                language = lang,
                note = "Cohere 原生要求指定语言，当前已强制锁定为 ${label(lang)}",
                lockSupported = true,
                effectiveForEngine = true
            )
            ModelKind.WHISPER -> if (lock) LangDecision(
                language = lang,
                note = "Whisper 已锁定为 ${label(lang)}",
                lockSupported = true,
                effectiveForEngine = true
            ) else LangDecision(
                language = "",
                note = "Whisper 自动检测语言（未锁定）",
                lockSupported = true,
                effectiveForEngine = true
            )
            ModelKind.CANARY -> {
                val ok = lang in CANARY_LANGS
                val use = if (ok) lang else "fr"
                LangDecision(
                    language = use,
                    note = if (ok) {
                        "Canary 已锁定为 ${label(use)}（只支持法 / 英 / 西 / 德）"
                    } else {
                        "Canary 不支持${label(lang)}，已回落到 ${label(use)}（只支持法 / 英 / 西 / 德）"
                    },
                    lockSupported = true,
                    effectiveForEngine = true
                )
            }
            ModelKind.QWEN -> LangDecision(
                language = "",
                note = "Qwen3-ASR 原生不支持锁定语言（纯自动检测）",
                lockSupported = false,
                effectiveForEngine = false
            )
            ModelKind.ZIPFORMER_STREAM -> LangDecision(
                language = "",
                note = "Zipformer 流式档原生自动识别中 / 英双语（不支持锁定语言）",
                lockSupported = false,
                effectiveForEngine = false
            )
            ModelKind.CLOUD -> LangDecision(
                language = "",
                note = "云端线上识别自动判断语种，无需手动锁定语言",
                lockSupported = false,
                effectiveForEngine = false
            )
        }
    }

    /** 定稿标签上显示的语言码 */
    fun badge(kind: ModelKind, lock: Boolean, language: String): String {
        val d = effective(kind, lock, language)
        return if (d.language.isBlank()) "auto" else d.language
    }
}

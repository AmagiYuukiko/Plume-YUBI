package com.yg.frenchasr.core

/**
 * Gemini 纠错 + 翻译的纯逻辑部分：请求体构造、响应解析。
 * 与桌面端 app/translate.py 的 SYSTEM_TEMPLATE / _build_user_prompt 保持同一套提示词结构，
 * 这样两端在同一段法语上给出的译文风格一致。
 */
object Gemini {

    /** 旧下拉列表用的 7 个常用目标语言（保持原顺序与显示名，勿破坏既有 UI） */
    val TARGETS: Map<String, String> = linkedMapOf(
        "zh" to "简体中文",
        "en" to "English",
        "fr" to "français",
        "ja" to "日本語",
        "ko" to "한국어",
        "de" to "Deutsch",
        "es" to "español"
    )

    /**
     * 全部 14 种 [LangPolicy.COHERE_LANGS] 的自然语言名。
     * 双语模式的目标语言不再只有旧下拉列表那 7 种；缺名字时提示词里只能塞裸代码，
     * 模型容易把 `it` 当成英文缩写之类的噪声。
     */
    val ALL_LANG_NAMES: Map<String, String> = linkedMapOf(
        "fr" to "français",
        "en" to "English",
        "zh" to "简体中文",
        "de" to "Deutsch",
        "es" to "español",
        "it" to "italiano",
        "pt" to "português",
        "nl" to "Nederlands",
        "pl" to "polski",
        "el" to "Ελληνικά",
        "ja" to "日本語",
        "ko" to "한국어",
        "vi" to "Tiếng Việt",
        "ar" to "العربية"
    )

    val MODELS: List<String> = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-pro",
        "gemini-2.0-flash",
        "gemini-2.5-flash-lite"
    )

    const val DEFAULT_MODEL = "gemini-2.5-flash"
    const val CONTEXT_BG = "【对话背景 / 术语表】"
    const val CONTEXT_HISTORY = "【前文对照（供术语与上下文参考）】"
    const val CONTEXT_TARGET = "【待处理的识别结果】"

    fun targetName(code: String): String = TARGETS[code] ?: ALL_LANG_NAMES[code] ?: code

    /**
     * 系统提示词。
     *
     * @param sourceLang 已知的原文语种（双语路由的 `detectedLang`）。
     *   为空时保持旧的「法语为主」行为，100% 向后兼容；
     *   非空时明确告知模型原文语种，只纠该语种的 ASR 错误，`corrected_source` 绝不翻译，
     *   `translation` 严格输出目标语种——否则中文原文会被按法语校对/输出，互译只剩一种语言。
     */
    fun systemPrompt(target: String, sourceLang: String? = null): String {
        val name = targetName(target)
        val src = sourceLang?.trim().orEmpty()
        if (src.isEmpty()) return legacySystemPrompt(target, name)

        val srcName = targetName(src)
        val sameLang = src == target
        return "你是专业的多语种音频转写校对员兼翻译。\n" +
            "输入是本地 ASR 的定稿文本，原文语种是 ${srcName}（$src）。\n" +
            "任务：\n" +
            "1) 只纠正原文中的 ${srcName} 识别错误（同音词、专有名词、标点、变音符号），" +
            "corrected_source 必须保持为 ${srcName}，绝不能把 corrected_source 翻译成其他语言；\n" +
            "2) 再把纠正后的内容严格翻译为 $name（$target），输出 translation。" +
            (if (sameLang) "原文与目标语言相同，translation 直接给出 $name 的润色版。"
            else "不要被前文历史里其他语种的对话带偏，translation 只用 $name。") + "\n" +
            "只输出 JSON，字段为 corrected_source 与 translation，不要任何解释。"
    }

    /** 旧版提示词：没有原文语种信息时沿用（桌面端 app/translate.py 的同一套结构） */
    private fun legacySystemPrompt(target: String, name: String): String =
        "你是专业法语音频转写校对员兼翻译。\n" +
            "输入是本地 ASR（法语为主）的定稿文本，可能包含同音词错误、专有名词误写、缺失重音符号。\n" +
            "任务：\n" +
            "1) 先在不改变原意的前提下纠正明显的法语识别错误（同音词、专有名词、标点、重音符号），输出 corrected_source；\n" +
            "2) 再把纠正后的内容翻译成 $name（语言代码 $target），输出 translation。\n" +
            "若原文已是 $name，则 translation 直接给出润色版。\n" +
            "只输出 JSON，字段为 corrected_source 与 translation，不要任何解释。"

    /** 与桌面端一致的三段式：对话背景 / 前文对照 / 待处理文本 */
    fun userPrompt(text: String, contextPrompt: String, history: List<String>): String {
        val sb = StringBuilder()
        if (contextPrompt.isNotBlank()) {
            sb.append(CONTEXT_BG).append('\n').append(contextPrompt.trim()).append("\n\n")
        }
        if (history.isNotEmpty()) {
            sb.append(CONTEXT_HISTORY).append('\n')
            history.forEachIndexed { idx, h -> if (h.isNotBlank()) sb.append(idx + 1).append(". ").append(h.trim()).append('\n') }
            sb.append('\n')
        }
        sb.append(CONTEXT_TARGET).append('\n').append(text.trim()).append('\n')
        return sb.toString()
    }

    /**
     * 组装 generateContent 请求体（含 responseSchema，强制结构化输出）。
     *
     * @param sourceLang 非空时透传给 [systemPrompt]，让模型知道原文语种并严格按该语种纠错、
     *   按 [target] 翻译；默认 null 与旧行为完全一致。
     */
    fun requestBody(
        text: String,
        target: String,
        contextPrompt: String,
        history: List<String>,
        temperature: Double = 0.2,
        sourceLang: String? = null
    ): String {
        val schema = mapOf(
            "type" to "OBJECT",
            "properties" to mapOf(
                "corrected_source" to mapOf("type" to "STRING"),
                "translation" to mapOf("type" to "STRING")
            ),
            "required" to listOf("corrected_source", "translation")
        )
        val body = linkedMapOf<String, Any?>(
            "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to systemPrompt(target, sourceLang)))),
            "contents" to listOf(
                mapOf(
                    "role" to "user",
                    "parts" to listOf(mapOf("text" to userPrompt(text, contextPrompt, history)))
                )
            ),
            "generationConfig" to mapOf(
                "temperature" to temperature,
                "responseMimeType" to "application/json",
                "responseSchema" to schema
            )
        )
        return MiniJson.stringify(body)
    }

    data class Result(val correctedSource: String, val translation: String)

    /** 解析模型返回；兼容被 ```json 包裹或直接裸 JSON 的情况 */
    fun parseResponse(raw: String?): Result {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return Result("", "")
        val cleaned = stripFences(text)
        val inner = runCatching { MiniJson.parse(cleaned) }.getOrNull()
        val corrected = MiniJson.path(inner, "corrected_source") ?: ""
        val translation = MiniJson.path(inner, "translation") ?: ""
        if (translation.isNotEmpty() || corrected.isNotEmpty()) return Result(corrected, translation)
        // 不是 JSON（比如模型只回了纯文本）：整段当成纠错后的原文，保持可用
        return Result(cleaned, "")
    }

    fun stripFences(text: String): String {
        var t = text.trim()
        if (t.startsWith("```")) {
            val nl = t.indexOf('\n')
            if (nl >= 0) t = t.substring(nl + 1)
            if (t.endsWith("```")) t = t.substring(0, t.length - 3)
        }
        return t.trim()
    }

    fun endpoint(model: String, base: String = "https://generativelanguage.googleapis.com/v1beta"): String =
        base.trimEnd('/') + "/models/" + model.trim() + ":generateContent"

    /** 是否值得重试（429 / 5xx / 网络） */
    fun retryable(status: Int): Boolean = status == 408 || status == 429 || status in 500..599 || status < 0
}

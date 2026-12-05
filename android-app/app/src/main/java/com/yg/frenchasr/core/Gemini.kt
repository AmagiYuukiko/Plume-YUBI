package com.yg.frenchasr.core

/**
 * Gemini 纠错 + 翻译的纯逻辑部分：请求体构造、响应解析。
 * 与桌面端 app/translate.py 的 SYSTEM_TEMPLATE / _build_user_prompt 保持同一套提示词结构，
 * 这样两端在同一段法语上给出的译文风格一致。
 */
object Gemini {

    val TARGETS: Map<String, String> = linkedMapOf(
        "zh" to "简体中文",
        "en" to "English",
        "fr" to "français",
        "ja" to "日本語",
        "ko" to "한국어",
        "de" to "Deutsch",
        "es" to "español"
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

    fun targetName(code: String): String = TARGETS[code] ?: code

    fun systemPrompt(target: String): String {
        val name = targetName(target)
        return "你是专业法语音频转写校对员兼翻译。\n" +
            "输入是本地 ASR（法语为主）的定稿文本，可能包含同音词错误、专有名词误写、缺失重音符号。\n" +
            "任务：\n" +
            "1) 先在不改变原意的前提下纠正明显的法语识别错误（同音词、专有名词、标点、重音符号），输出 corrected_source；\n" +
            "2) 再把纠正后的内容翻译成 $name（语言代码 $target），输出 translation。\n" +
            "若原文已是 $name，则 translation 直接给出润色版。\n" +
            "只输出 JSON，字段为 corrected_source 与 translation，不要任何解释。"
    }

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

    /** 组装 generateContent 请求体（含 responseSchema，强制结构化输出） */
    fun requestBody(
        text: String,
        target: String,
        contextPrompt: String,
        history: List<String>,
        temperature: Double = 0.2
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
            "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to systemPrompt(target)))),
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

package com.yg.frenchasr.core

/**
 * 免 Key 翻译引擎的纯逻辑部分：URL 构造 + 响应解析。
 * 刻意不碰 Android API，方便 JVM 单元测试逐个断言（响应样例都是真实端点返回过的形状）。
 */
object FreeTranslateParse {

    /** Gemini（需要 Key） */
    const val GEMINI = "gemini"

    /** Google 网页翻译端点，免 Key */
    const val GOOGLE = "google-free"

    /** MyMemory 公共翻译 API，免 Key（匿名每天有字符配额） */
    const val MYMEMORY = "mymemory"

    /** 纯端侧 OPUS-MT：法语 → 英语 → 中文 两段级联，ONNX int8 合计约 282 MB，不联网 */
    const val LOCAL_OPUS = "local-opus"

    /** 纯端侧 NLLB-600M：多语（Flores-200）单跳直译，支持双语双向互译，ONNX int8 约 1.1 GB，不联网 */
    const val LOCAL_NLLB = "local-nllb"

    val ENGINE_IDS = listOf(GEMINI, GOOGLE, MYMEMORY, LOCAL_OPUS, LOCAL_NLLB)

    /** 是否走端侧模型（不需要网络和 Key） */
    fun isLocal(id: String?): Boolean = normalize(id) == LOCAL_OPUS || normalize(id) == LOCAL_NLLB

    fun label(id: String): String = when (normalize(id)) {
        GOOGLE -> "Google 翻译（免 Key）"
        MYMEMORY -> "MyMemory（免 Key）"
        LOCAL_OPUS -> "本地 OPUS-MT（离线，≈282 MB）"
        LOCAL_NLLB -> "本地 NLLB-600M（离线，≈1.1 GB）"
        else -> "Gemini（需 Key）"
    }

    fun hint(id: String): String = when (normalize(id)) {
        GOOGLE -> "免 Key 直连 translate.googleapis.com，速度快、只给译文不纠错；国内网络可能需要代理"
        MYMEMORY -> "免 Key 调用 api.mymemory.translated.net，匿名有每日字符配额，只给译文不纠错"
        LOCAL_OPUS -> "纯端侧，先译成英文再译成中文（两跳），速度快但术语会被二次损耗；只做 fr→zh"
        LOCAL_NLLB -> "纯端侧，NLLB-600M 多语直译（单跳），支持中/英/法/日/韩等 14 种语言双向互译（默认 fr→zh）；模型大、每句 1.5–3 秒"
        else -> "Gemini 走 generateContent，同时做上下文纠错 + 翻译，需要 API Key"
    }

    /** 是否必须填 API Key */
    fun needsKey(id: String): Boolean = normalize(id) == GEMINI

    /** 是否支持把对话提示词当作上下文（只有 Gemini 用得上） */
    fun usesContext(id: String): Boolean = normalize(id) == GEMINI

    fun normalize(id: String?): String = if (id != null && id in ENGINE_IDS) id else GEMINI

    fun googleTarget(target: String): String = when (target) {
        "zh" -> "zh-CN"
        else -> target
    }

    fun myMemoryTarget(target: String): String = googleTarget(target)

    /** MyMemory 必须给源语言，没有 auto；拿不到就按法语处理 */
    fun myMemorySource(language: String): String =
        if (language.isBlank() || language.equals("auto", true)) "fr" else language

    fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    fun googleUrl(text: String, target: String, source: String = "auto"): String {
        // 显式源语种能避免短词被 Google 猜错（"oui" / "好" 之类），默认仍交给 Google 自动判断。
        val sl = source.trim().let { if (it.isEmpty() || it.equals("auto", true)) "auto" else googleTarget(it) }
        return "https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + sl +
            "&tl=" + googleTarget(target) + "&dt=t&q=" + encode(text)
    }

    fun myMemoryUrl(text: String, source: String, target: String): String =
        "https://api.mymemory.translated.net/get?q=" + encode(text) +
            "&langpair=" + encode(myMemorySource(source) + "|" + myMemoryTarget(target))

    /**
     * Google 的响应形如
     * [[["你好","Bonjour",null,null,10]],null,"fr",...]
     * 第 0 项是分段数组，每段的第 0 个元素才是译文，需要拼起来。
     */
    fun parseGoogle(body: String): String? {
        val root = runCatching { MiniJson.parse(body) }.getOrNull() as? List<*> ?: return null
        val segments = root.firstOrNull() as? List<*> ?: return null
        val sb = StringBuilder()
        for (seg in segments) {
            val arr = seg as? List<*> ?: continue
            val piece = arr.firstOrNull() as? String ?: continue
            sb.append(piece)
        }
        return sb.toString().ifBlank { null }
    }

    /**
     * MyMemory 的响应形如
     * {"responseData":{"translatedText":"你好","match":1},"responseStatus":200,"responseDetails":""}
     * 配额用尽时 status 可能是 403/429，或者仍回 200 但译文里带 "MYMEMORY WARNING"。
     */
    fun parseMyMemory(body: String): Pair<String?, String?> {
        val root = runCatching { MiniJson.parse(body) }.getOrNull()
        val text = MiniJson.path(root, "responseData", "translatedText")
        val status = MiniJson.path(root, "responseStatus")
        val details = MiniJson.path(root, "responseDetails")
        if (text.isNullOrBlank()) return null to (details?.takeIf { it.isNotBlank() } ?: "MyMemory 未返回译文")
        if (status != null && status != "200") return null to (details?.takeIf { it.isNotBlank() } ?: "MyMemory 返回 $status")
        if (text.contains("MYMEMORY WARNING", ignoreCase = true)) return null to text
        return text to null
    }
}

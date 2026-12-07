package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini JSON 纠错翻译解析 + 上下文拼接 */
class GeminiTest {

    private val sample = """
        {
          "candidates": [
            {
              "content": {
                "parts": [
                  { "text": "{\"corrected_source\":\"Nous testons la reconnaissance vocale.\",\"translation\":\"我们在测试语音识别。\"}" }
                ]
              }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsePlainJson() {
        val r = Gemini.parseResponse("{\"corrected_source\":\"Bonjour\",\"translation\":\"你好\"}")
        assertEquals("Bonjour", r.correctedSource)
        assertEquals("你好", r.translation)
    }

    @Test
    fun parseFencedJson() {
        val r = Gemini.parseResponse("```json\n{\"corrected_source\":\"Salut\",\"translation\":\"嗨\"}\n```")
        assertEquals("Salut", r.correctedSource)
        assertEquals("嗨", r.translation)
    }

    @Test
    fun parseWholeResponseBody() {
        // 直接把 generateContent 整个响应丢进去也要能挖出文本
        val root = MiniJson.parse(sample)
        val text = MiniJson.path(root, "candidates", "0", "content", "parts", "0", "text")!!
        val r = Gemini.parseResponse(text)
        assertEquals("Nous testons la reconnaissance vocale.", r.correctedSource)
        assertEquals("我们在测试语音识别。", r.translation)
    }

    @Test
    fun parseGarbageFallsBackToRawText() {
        val r = Gemini.parseResponse("纯文本结果")
        assertEquals("纯文本结果", r.correctedSource)
    }

    @Test
    fun requestBodyCarriesContext() {
        val body = Gemini.requestBody(
            "le dossier d'AMM",
            "zh",
            "会议在 Clermont-Ferrand 举行",
            listOf("Première phrase.", "Deuxième phrase.")
        )
        assertTrue(body.contains("le dossier d'AMM"))
        assertTrue(body.contains(Gemini.CONTEXT_BG))
        assertTrue(body.contains("Clermont-Ferrand"))
        assertTrue(body.contains(Gemini.CONTEXT_HISTORY))
        assertTrue(body.contains("Première phrase."))
        assertTrue(body.contains(Gemini.CONTEXT_TARGET))
        assertTrue(body.contains("responseSchema"))
        assertTrue(body.contains("corrected_source"))
        assertTrue(body.contains("简体中文"))
    }

    @Test
    fun requestBodyOmitsEmptyContext() {
        val body = Gemini.requestBody("Bonjour", "zh", "", emptyList())
        assertFalse(body.contains(Gemini.CONTEXT_BG))
        assertFalse(body.contains(Gemini.CONTEXT_HISTORY))
        assertTrue(body.contains(Gemini.CONTEXT_TARGET))
    }

    @Test
    fun retryableStatuses() {
        assertTrue(Gemini.retryable(429))
        assertTrue(Gemini.retryable(500))
        assertTrue(Gemini.retryable(503))
        assertTrue(Gemini.retryable(-1))
        assertFalse(Gemini.retryable(400))
        assertFalse(Gemini.retryable(403))
        assertFalse(Gemini.retryable(200))
    }

    @Test
    fun endpointUsesV1beta() {
        assertTrue(Gemini.endpoint("gemini-2.5-flash").endsWith("/v1beta/models/gemini-2.5-flash:generateContent"))
        assertTrue(Gemini.endpoint("gemini-2.5-pro", "https://proxy.local/v1beta").startsWith("https://proxy.local/v1beta"))
    }

    // ---------------------------------------------------------------- 14 语种命名

    @Test
    fun allFourteenCohereLanguagesHaveNaturalNames() {
        assertEquals(14, Gemini.ALL_LANG_NAMES.size)
        assertEquals(LangPolicy.COHERE_LANGS.toSet(), Gemini.ALL_LANG_NAMES.keys)
        // 旧 7 种保持原显示名
        assertEquals("简体中文", Gemini.targetName("zh"))
        assertEquals("English", Gemini.targetName("en"))
        assertEquals("français", Gemini.targetName("fr"))
        assertEquals("日本語", Gemini.targetName("ja"))
        assertEquals("한국어", Gemini.targetName("ko"))
        assertEquals("Deutsch", Gemini.targetName("de"))
        assertEquals("español", Gemini.targetName("es"))
        // 新增 7 种必须给出自然语言名，而不是裸代码
        assertEquals("italiano", Gemini.targetName("it"))
        assertEquals("português", Gemini.targetName("pt"))
        assertEquals("Nederlands", Gemini.targetName("nl"))
        assertEquals("polski", Gemini.targetName("pl"))
        assertEquals("Ελληνικά", Gemini.targetName("el"))
        assertEquals("Tiếng Việt", Gemini.targetName("vi"))
        assertEquals("العربية", Gemini.targetName("ar"))
        // 未知码仍原样返回
        assertEquals("xx", Gemini.targetName("xx"))
    }

    // ---------------------------------------------------------------- 提示词不再硬编码法语

    @Test
    fun legacySystemPromptWithoutSourceKeepsOldBehaviour() {
        val p = Gemini.systemPrompt("zh")
        assertTrue(p.contains("法语为主"))
        assertTrue(p.contains("简体中文"))
    }

    /**
     * 双语提示词的三条硬约束：只纠源语种的错误、corrected_source 不翻译、
     * translation 严格输出目标语种（否则互译只剩一种语言）。
     */
    private fun assertBilingualPrompt(
        p: String,
        srcName: String,
        srcCode: String,
        tgtName: String,
        tgtCode: String
    ) {
        assertFalse("$srcCode→$tgtCode 不该再自称法语音频转写校对员", p.contains("法语音频转写校对员"))
        assertTrue(p, p.contains("原文语种是 $srcName（$srcCode）"))
        assertTrue(p, p.contains("只纠正原文中的 $srcName 识别错误"))
        assertTrue(p, p.contains("corrected_source 必须保持为 $srcName"))
        assertTrue(p, p.contains("绝不能把 corrected_source 翻译"))
        assertTrue(p, p.contains("严格翻译为 $tgtName（$tgtCode）"))
        assertTrue(p, p.contains("translation 只用 $tgtName"))
    }

    @Test
    fun systemPromptZhToFrIsSourceAware() {
        val p = Gemini.systemPrompt("fr", "zh")
        assertBilingualPrompt(p, "简体中文", "zh", "français", "fr")
        assertTrue(p.contains("不要被前文历史里其他语种的对话带偏"))
    }

    @Test
    fun systemPromptFrToZhIsSourceAware() {
        val p = Gemini.systemPrompt("zh", "fr")
        assertBilingualPrompt(p, "français", "fr", "简体中文", "zh")
    }

    @Test
    fun systemPromptEnToJaIsSourceAware() {
        val p = Gemini.systemPrompt("ja", "en")
        assertBilingualPrompt(p, "English", "en", "日本語", "ja")
    }

    @Test
    fun sourceLangEqualTargetAsksForPolishedSameLanguage() {
        val p = Gemini.systemPrompt("fr", "fr")
        assertTrue(p.contains("原文与目标语言相同"))
        assertTrue(p.contains("润色版"))
    }

    @Test
    fun requestBodyCarriesSourceLangIntoSystemInstruction() {
        val body = Gemini.requestBody(
            "你好，请问洗手间在哪？", "fr", "", emptyList(), sourceLang = "zh"
        )
        assertTrue(body.contains("简体中文（zh）"))
        assertTrue(body.contains("français（fr）"))
        assertFalse(body.contains("法语音频转写校对员"))
        // 仍然是合法 JSON 且带结构化输出 schema
        assertTrue(body.contains("responseSchema"))
        assertTrue(body.contains("corrected_source"))
    }

    @Test
    fun requestBodyWithoutSourceLangStaysBackwardCompatible() {
        val body = Gemini.requestBody("Bonjour", "zh", "", emptyList())
        assertTrue(body.contains("法语为主"))
        assertTrue(body.contains("简体中文"))
        assertTrue(body.contains("temperature"))
    }

    @Test
    fun blankSourceLangIsTreatedAsUnknown() {
        assertTrue(Gemini.systemPrompt("zh", "   ").contains("法语为主"))
        assertTrue(Gemini.systemPrompt("zh", "").contains("法语为主"))
        assertTrue(Gemini.requestBody("Bonjour", "zh", "", emptyList(), sourceLang = "  ").contains("法语为主"))
    }
}

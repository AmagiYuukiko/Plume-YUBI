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
}

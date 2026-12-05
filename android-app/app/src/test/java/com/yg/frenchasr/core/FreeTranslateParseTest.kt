package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 免 Key 翻译引擎的解析与映射规则（样例取自真实端点返回的形状） */
class FreeTranslateParseTest {

    @Test
    fun googleParsesSingleSegment() {
        val body = """[[["你好","Bonjour",null,null,10]],null,"fr"]"""
        assertEquals("你好", FreeTranslateParse.parseGoogle(body))
    }

    @Test
    fun googleJoinsMultipleSegments() {
        val body = """[[["早上好，","Bonjour, ",null,null,10],["欢迎来到这个工作台。","bienvenue dans cet atelier.",null,null,3]],null,"fr"]"""
        assertEquals("早上好，欢迎来到这个工作台。", FreeTranslateParse.parseGoogle(body))
    }

    @Test
    fun googleReturnsNullOnGarbage() {
        assertNull(FreeTranslateParse.parseGoogle("<html>403</html>"))
        assertNull(FreeTranslateParse.parseGoogle("[[[]]]"))
    }

    @Test
    fun myMemoryParsesTranslation() {
        val body = """{"responseData":{"translatedText":"你好","match":1},"responseStatus":200,"responseDetails":""}"""
        val (text, err) = FreeTranslateParse.parseMyMemory(body)
        assertEquals("你好", text)
        assertNull(err)
    }

    @Test
    fun myMemoryDetectsQuotaWarning() {
        val body = """{"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS FOR TODAY"},"responseStatus":200,"responseDetails":""}"""
        val (text, err) = FreeTranslateParse.parseMyMemory(body)
        assertNull(text)
        assertTrue(err!!.contains("MYMEMORY WARNING"))
    }

    @Test
    fun myMemoryDetectsErrorStatus() {
        val body = """{"responseData":{"translatedText":""},"responseStatus":403,"responseDetails":"INVALID LANGUAGE PAIR"}"""
        val (text, err) = FreeTranslateParse.parseMyMemory(body)
        assertNull(text)
        assertEquals("INVALID LANGUAGE PAIR", err)
    }

    @Test
    fun targetMappingUsesGoogleStyleChinese() {
        assertEquals("zh-CN", FreeTranslateParse.googleTarget("zh"))
        assertEquals("zh-CN", FreeTranslateParse.myMemoryTarget("zh"))
        assertEquals("ja", FreeTranslateParse.googleTarget("ja"))
        assertEquals("fr", FreeTranslateParse.myMemorySource(""))
        assertEquals("en", FreeTranslateParse.myMemorySource("en"))
    }

    @Test
    fun engineMetadata() {
        assertTrue(FreeTranslateParse.needsKey(FreeTranslateParse.GEMINI))
        assertFalse(FreeTranslateParse.needsKey(FreeTranslateParse.GOOGLE))
        assertFalse(FreeTranslateParse.needsKey(FreeTranslateParse.MYMEMORY))
        assertFalse(FreeTranslateParse.usesContext(FreeTranslateParse.GOOGLE))
        assertTrue(FreeTranslateParse.usesContext(FreeTranslateParse.GEMINI))
        assertEquals(FreeTranslateParse.GEMINI, FreeTranslateParse.normalize("不存在的引擎"))
        assertEquals(FreeTranslateParse.MYMEMORY, FreeTranslateParse.normalize(FreeTranslateParse.MYMEMORY))
    }

    @Test
    fun urlsCarryEncodingAndTarget() {
        val g = FreeTranslateParse.googleUrl("Bonjour et bienvenue", "zh")
        assertTrue(g.startsWith("https://translate.googleapis.com/translate_a/single?client=gtx"))
        assertTrue(g.contains("tl=zh-CN"))
        assertTrue(g.contains("q=Bonjour+et+bienvenue"))

        val m = FreeTranslateParse.myMemoryUrl("Bonjour", "fr", "zh")
        assertTrue(m.contains("langpair=fr%7Czh-CN"))
    }

    @Test
    fun settingsRoundTripKeepsEngine() {
        val s = AsrSettings(translateEngine = FreeTranslateParse.GOOGLE).sanitized()
        assertEquals(FreeTranslateParse.GOOGLE, s.translateEngine)
        val back = AsrSettings.fromJson(s.toJson())
        assertEquals(FreeTranslateParse.GOOGLE, back.translateEngine)
        val bad = AsrSettings(translateEngine = "nope").sanitized()
        assertEquals(FreeTranslateParse.GEMINI, bad.translateEngine)
    }
}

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
        assertTrue(g.contains("sl=auto"))
        assertTrue(g.contains("tl=zh-CN"))
        assertTrue(g.contains("q=Bonjour+et+bienvenue"))

        val m = FreeTranslateParse.myMemoryUrl("Bonjour", "fr", "zh")
        assertTrue(m.contains("langpair=fr%7Czh-CN"))
    }

    @Test
    fun googleUrlDefaultsToAutoSource() {
        assertTrue(FreeTranslateParse.googleUrl("Bonjour", "zh").contains("sl=auto"))
        assertTrue(FreeTranslateParse.googleUrl("Bonjour", "zh", "auto").contains("sl=auto"))
        assertTrue(FreeTranslateParse.googleUrl("Bonjour", "zh", "  ").contains("sl=auto"))
        assertTrue(FreeTranslateParse.googleUrl("Bonjour", "zh", "AUTO").contains("sl=auto"))
    }

    @Test
    fun googleUrlUsesExplicitSourceLanguage() {
        // zh 要映射成 Google 认的 zh-CN，否则短词会被当成别的语种直接不翻译
        val zhToFr = FreeTranslateParse.googleUrl("你好", "fr", "zh")
        assertTrue(zhToFr.contains("sl=zh-CN"))
        assertTrue(zhToFr.contains("tl=fr"))
        assertFalse("显式源语种不能被 auto 覆盖", zhToFr.contains("sl=auto"))

        val frToZh = FreeTranslateParse.googleUrl("Bonjour", "zh", "fr")
        assertTrue(frToZh.contains("sl=fr"))
        assertTrue(frToZh.contains("tl=zh-CN"))
        assertFalse(frToZh.contains("sl=auto"))

        val enToJa = FreeTranslateParse.googleUrl("Hello", "ja", "en")
        assertTrue(enToJa.contains("sl=en"))
        assertTrue(enToJa.contains("tl=ja"))
    }

    @Test
    fun nllbHintDescribesBidirectionalMultilingual() {
        val hint = FreeTranslateParse.hint(FreeTranslateParse.LOCAL_NLLB)
        assertTrue(hint, hint.contains("14 种"))
        assertTrue(hint, hint.contains("双向"))
        // 「只做 fr→zh」是过时口径，必须去掉（默认方向仍可提及）
        assertFalse(hint, hint.contains("只做 fr→zh"))
        // OPUS 仍是单向，提示保留
        assertTrue(FreeTranslateParse.hint(FreeTranslateParse.LOCAL_OPUS).contains("只做 fr→zh"))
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

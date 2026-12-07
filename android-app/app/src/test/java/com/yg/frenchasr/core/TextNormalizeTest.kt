package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 识别结果后处理测试（纯 JVM）。
 *
 * 两条主线：
 *  - Cohere 自带 `usePunct`：只许清理空白，**一个标点都不许加/换**；
 *  - Canary / Whisper / Qwen（以及未知模型）：去汉字间空格、归一数字与单位、修标点间距、
 *    句首大写、缺结尾就补 `。` / `.`。
 */
class TextNormalizeTest {

    private fun n(text: String, lang: String = "", kind: ModelKind? = null): String =
        TextNormalize.normalize(text, lang, kind)

    // ------------------------------------------------------------------ 空白

    @Test
    fun blankAndWhitespaceOnlyStayEmpty() {
        assertEquals("", TextNormalize.normalize(""))
        assertEquals("", TextNormalize.normalize("   "))
        assertEquals("", TextNormalize.normalize("\n\t  \r\n"))
        assertEquals("", TextNormalize.normalize("  ", "fr", ModelKind.COHERE))
    }

    @Test
    fun whitespaceRunsCollapseToOneSpace() {
        assertEquals("Bonjour, monde.", n("  Bonjour,    monde  ", "fr"))
        assertEquals("你好，世界。", n("你好，   世界", "zh"))
    }

    // ------------------------------------------------------------------ Cohere

    @Test
    fun cohereNeverAddsPunctuation() {
        // 已经是完整句子：原样返回（不能变成「Bonjour!。」这种鬼东西）
        assertEquals("Bonjour! 你好。 Comment ça va?", n("Bonjour!  你好。 Comment ça va?", "fr", ModelKind.COHERE))
        assertEquals("Done.", n("Done.", "en", ModelKind.COHERE))
        // 没有结尾也不补
        assertEquals("hello world", n("hello world", "en", ModelKind.COHERE))
        assertEquals("你好世界", n("你 好 世 界", "zh", ModelKind.COHERE))
        // 中文标点原样保留，只收掉多余空格
        assertEquals("你好，世界。我们开始", n("你好，世界。我们开始", "zh", ModelKind.COHERE))
    }

    @Test
    fun cohereKeepsNativePunctuationCharacters() {
        // 半角问号/逗号在 Cohere 分支里不转全角，也不补空格
        assertEquals("你好, 世界?", n("你好, 世界?", "zh", ModelKind.COHERE))
        // 法语：连 `?` 前的空格都不动（最小改动原则），更不会双标点
        assertEquals("Bonjour !", n("Bonjour !", "fr", ModelKind.COHERE))
    }

    @Test
    fun cohereOnlyCleansSpacesBeforeCommaAndDotForNonFrench() {
        assertEquals("Hello, world", n("Hello , world", "en", ModelKind.COHERE))
        assertEquals("你好，世界", n("你好 ， 世界", "zh", ModelKind.COHERE))
    }

    // ------------------------------------------------------------------ 中文

    @Test
    fun chineseRemovesInterCharacterSpacesAndAppendsFullStop() {
        assertEquals("你好世界。", n("你 好 世 界", "zh", ModelKind.CANARY))
        assertEquals("今天天气不错。", n("今天 天气 不错", "zh", ModelKind.QWEN))
    }

    @Test
    fun chineseConvertsAsciiPunctuationNextToHan() {
        assertEquals("今天天气不错，我们去公园吧。", n("今天天气不错, 我们去公园吧", "zh", ModelKind.QWEN))
        assertEquals("你好，世界？", n("你 好 , 世 界 ?", "zh", ModelKind.QWEN))
        assertEquals("真的吗！好厉害！", n("真的吗!好厉害!", "zh", ModelKind.CANARY))
    }

    @Test
    fun chineseKeepsLatinTermsWhileDroppingHanSpaces() {
        assertEquals("今天会议讨论 pharmacovigilance。", n("今天 会议 讨论 pharmacovigilance", "zh", ModelKind.QWEN))
        assertTrue(TextNormalize.isCjkDominant("今天会议讨论 pharmacovigilance", "zh"))
    }

    @Test
    fun chineseKeepsDecimalsAndNumbers() {
        assertEquals("价格是 3.14 元。", n("价格是 3.14 元", "zh"))
        assertEquals("一共 1,000 个。", n("一共 1,000 个", "zh"))
    }

    // ------------------------------------------------------------------ 法语

    @Test
    fun frenchCapitalizesIncludingAccents() {
        assertEquals("Été à paris.", n("été à paris", "fr", ModelKind.CANARY))
        assertEquals("Ça coûte 25€.", n("ça coûte 25 €", "fr", ModelKind.WHISPER))
        assertEquals("À bientôt.", n("à bientôt", "fr"))
    }

    @Test
    fun frenchNormalizesNumbersUnitsAndClock() {
        assertEquals(
            "Bonjour, j'ai 100% de réduction à 14h30.",
            n("bonjour , j'ai 100 % de réduction à 14 h 30", "fr", ModelKind.WHISPER)
        )
        assertEquals("Il fait 3,14 degrés.", n("il fait 3 , 14 degrés", "fr"))
        assertEquals("C'est 3.14 en anglais.", n("c'est 3 . 14 en anglais", "fr"))
    }

    @Test
    fun frenchPutsSpaceBeforeQuestionAndExclamation() {
        assertEquals("Vraiment ? Oui !", n("Vraiment? Oui!", "fr", ModelKind.CANARY))
        assertEquals("Pourquoi ? Parce que.", n("Pourquoi?   Parce que", "fr"))
    }

    // ------------------------------------------------------------------ 英语

    @Test
    fun englishCapitalizesAndCleansComma() {
        assertEquals("Hello, world.", n("hello , world", "en", ModelKind.WHISPER))
        assertEquals("Pi is 3.14 today.", n("pi is 3.14 today", "en"))
    }

    @Test
    fun englishKeepsUrlsAndEmailsIntact() {
        assertEquals(
            "Visit https://example.com/very-long_path?q=1 for more.",
            n("visit https://example.com/very-long_path?q=1 for more", "en")
        )
        assertEquals("Write to a.b+tag@example.co.uk now.", n("write to a.b+tag@example.co.uk now", "en"))
        // 法语也不会把 https:// 里的冒号拆开
        assertEquals("Voir https://example.com/a?b=1 pour la doc.", n("voir https://example.com/a?b=1 pour la doc", "fr"))
    }

    // ------------------------------------------------------------------ 混排

    @Test
    fun mixedChineseAndFrenchTerm() {
        assertEquals("今天会议讨论 pharmacovigilance。", n("今天 会议 讨论 pharmacovigilance", "zh", ModelKind.QWEN))
        // 已经是句号结尾就不重复
        assertEquals("今天会议讨论 pharmacovigilance。", n("今天会议讨论 pharmacovigilance。", "zh"))
    }

    @Test
    fun cjkDominanceDependsOnLanguageOrCharacterCount() {
        assertTrue(TextNormalize.isCjkDominant("你好世界", ""))
        assertTrue(TextNormalize.isCjkDominant("abc", "zh"))
        assertTrue(TextNormalize.isCjkDominant("こんにちは", "ja"))
        assertFalse(TextNormalize.isCjkDominant("Bonjour tout le monde", "fr"))
        assertFalse(TextNormalize.isCjkDominant("Hello 你好 world of many words", ""))
        assertFalse(TextNormalize.isCjkDominant("", ""))
    }

    // ------------------------------------------------------------------ 已带标点

    @Test
    fun alreadyPunctuatedSentencesAreNotDoubled() {
        assertEquals("Bonjour !", n("Bonjour !", "fr"))
        assertEquals("你好吗？", n("你好吗？", "zh"))
        assertEquals("Done.", n("Done.", "en"))
        assertEquals("Vraiment…", n("Vraiment…", "fr"))
        assertEquals("Il a dit « bonjour »", n("il a dit « bonjour »", "fr"))
        assertEquals("Trois points...", n("trois points...", "fr"))
        // 结尾是右括号也算有结尾
        assertEquals("Note (voir plus haut)", n("note (voir plus haut)", "fr"))
    }

    @Test
    fun shortFragmentsDoNotGetInventedPunctuation() {
        // 太短（拉丁 < 4 字符且汉字 < 2）就不补，免得把草稿行变成满屏句号
        assertEquals("Ok", n("ok", "en"))
        assertEquals("3.14", n("3.14", "en"))
    }
}

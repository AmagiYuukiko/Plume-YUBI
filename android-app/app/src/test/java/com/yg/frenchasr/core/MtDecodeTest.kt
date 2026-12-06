package com.yg.frenchasr.core

import com.yg.frenchasr.cloud.OrtMt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MtDecodeTest {

    @Test
    fun mapsAllPrimaryLanguageCodesToFlores200() {
        val expected = mapOf(
            "fr" to "fra_Latn",
            "zh" to "zho_Hans",
            "en" to "eng_Latn",
            "de" to "deu_Latn",
            "es" to "spa_Latn",
            "ja" to "jpn_Jpan",
            "ko" to "kor_Hang",
        )
        for ((iso, flores) in expected) {
            assertEquals(flores, MtDecode.NLLB_LANGS[iso])
            assertEquals(flores, MtDecode.toNllbLang(iso))
            assertEquals(flores, MtDecode.toNllbLang(iso.uppercase()))
            assertEquals(flores, MtDecode.toNllbLang(flores))
        }
    }

    @Test
    fun resolvesLocaleVariantsAndFallbacks() {
        assertEquals("zho_Hans", MtDecode.toNllbLang("zh-CN"))
        assertEquals("zho_Hant", MtDecode.toNllbLang("zh-TW"))
        assertEquals("zho_Hant", MtDecode.toNllbLang("zh_HK"))
        assertEquals("fra_Latn", MtDecode.toNllbLang("fr-FR"))
        assertEquals("rus_Cyrl", MtDecode.toNllbLang("rus_Cyrl"))
        assertNull(MtDecode.toNllbLang(null))
        assertNull(MtDecode.toNllbLang(""))
        assertNull(MtDecode.toNllbLang("auto"))
        assertNull(MtDecode.toNllbLang("unknown-lang"))
        assertEquals("fra_Latn", MtDecode.resolveNllbLang("auto", MtDecode.DEFAULT_SRC_LANG))
        assertEquals("zho_Hans", MtDecode.resolveNllbLang(null, MtDecode.DEFAULT_TGT_LANG))
    }

    @Test
    fun singleTokenEarlyStopSupportsAllSentencePunctuationAndAssBrace() {
        val puncts = listOf("。", ".", "？", "?", "！", "!", "! ")
        for (p in puncts) {
            assertNull("<=4 tokens 不应早停: $p", MtDecode.shouldStopOnToken(p, 4))
            assertEquals(
                "5 tokens 应触发标点早停: $p",
                MtDecode.StopReason.PUNCT,
                MtDecode.shouldStopOnToken(p, 5),
            )
        }
        assertEquals(MtDecode.StopReason.ASS, MtDecode.shouldStopOnToken("{", 1))
        assertEquals(MtDecode.StopReason.ASS, MtDecode.shouldStopOnToken("{\\fn黑体", 2))
        assertEquals(MtDecode.StopReason.ASS, MtDecode.shouldStopOnToken("举行 {", 6))
        assertNull(MtDecode.shouldStopOnToken("bonjour", 8))
        assertNull(MtDecode.shouldStopOnToken("", 8))
    }

    @Test
    fun cleanOutputRemovesClosedAndTruncatedAssTags() {
        assertEquals("你好世界", MtDecode.cleanOutput("你好{\\fn黑体\\fs18}世界"))
        assertEquals("会议将在明天举行", MtDecode.cleanOutput("会议将在明天举行 {\\fn"))
        assertEquals("你好 世界", MtDecode.cleanOutput(" , 你好}世界、 - "))
    }

    @Test
    fun splitAndJoinClausesHandleFrenchNumbersAndChineseCommas() {
        val fr = "Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare."
        assertEquals(
            listOf(
                "Le dossier d'AMM a été déposé en mars,",
                "et nous surveillons un effet indésirable rare.",
            ),
            MtDecode.splitClauses(fr),
        )

        // 太短的引导片段与下一段合并，避免孤立翻译
        assertEquals(
            listOf("Oui, c'est une excellente idée pour notre projet."),
            MtDecode.splitClauses("Oui, c'est une excellente idée pour notre projet."),
        )

        // 欧式小数与时间不能被误切
        val numeric = "Le taux atteint 1,500 à 14:30."
        assertEquals(listOf(numeric), MtDecode.splitClauses(numeric))

        // 中文全角逗号无空格也能按长从句切分，短片段合并时不插入额外空格
        val zhLong = "在今天下午的产品评审会议上，我们将重点讨论下一季度的技术路线。"
        assertEquals(
            listOf("在今天下午的产品评审会议上，", "我们将重点讨论下一季度的技术路线。"),
            MtDecode.splitClauses(zhLong),
        )
        val zhShort = "今天很好，明天继续努力吧。"
        assertEquals(listOf("今天很好，明天继续努力吧。"), MtDecode.splitClauses(zhShort))

        // 拼接按目标语言书写习惯处理空格
        assertEquals("第一部分第二部分", MtDecode.joinClauses(listOf("第一部分", "第二部分"), "zho_Hans"))
        assertEquals(
            "Première partie deuxième partie",
            MtDecode.joinClauses(listOf("Première partie", "deuxième partie"), "fra_Latn"),
        )
    }

    @Test
    fun repeatPenaltyOnlyAppliesToRecentEightTokensAndHandlesNegativeLogits() {
        val logits = floatArrayOf(1.10f, 1.00f, -1.00f, 0.50f)
        // idx 0 出现在 9 步前（窗口外，不应惩罚）；idx 1 在窗口内（1.00 / 1.15 ≈ 0.87）；idx 2 在窗口内（-1.00 * 1.15 = -1.15）
        val recent = listOf(0L, 3L, 3L, 3L, 3L, 3L, 3L, 1L, 2L)
        val best = MtDecode.applyRepeatPenaltyAndArgmax(logits, recent)
        assertEquals(0, best)
        assertEquals(1.10f, logits[0], 1e-5f)
        assertEquals(1.00f / 1.15f, logits[1], 1e-5f)
        assertEquals(-1.15f, logits[2], 1e-5f)
        assertTrue(logits[3] < 0.50f)
    }

    @Test
    fun top3IndicesFindsHighestThreeWithoutFullSort() {
        val logits = floatArrayOf(-3f, 2.5f, 9.1f, 0.4f, 5.2f, 9.0f)
        assertArrayEquals(intArrayOf(2, 5, 4), MtDecode.top3Indices(logits))
        assertArrayEquals(intArrayOf(1, 0), MtDecode.top3Indices(floatArrayOf(1f, 3f)))
        assertArrayEquals(IntArray(0), MtDecode.top3Indices(FloatArray(0)))
    }

    @Test
    fun ortMtTranslateKeepsBackwardCompatibleAndBilingualSignatures() {
        val dir = Files.createTempDirectory("ortmt-sig").toFile()
        try {
            val mt = OrtMt(dir)
            val r1 = mt.translate("Bonjour")
            assertFalse(r1.ok)
            assertEquals("未选择本地引擎", r1.error)

            val r2 = mt.translate("   ", srcLang = "zh", tgtLang = "fr")
            assertFalse(r2.ok)
            assertEquals("空文本", r2.error)

            val r3 = mt.translate("你好", srcLang = "zh", tgtLang = "fr")
            assertFalse(r3.ok)
            assertEquals("未选择本地引擎", r3.error)
        } finally {
            dir.deleteRecursively()
        }
    }
}

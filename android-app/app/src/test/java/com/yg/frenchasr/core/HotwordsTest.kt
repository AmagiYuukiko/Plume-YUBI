package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 提示词 → 热词提取 */
class HotwordsTest {

    @Test
    fun extractsFromMixedSeparators() {
        val prompt = "会议在 Clermont-Ferrand 举行；涉及 pharmacovigilance、effet indésirable\nAMM 与 Sherpa-ONNX。"
        val list = Hotwords.list(prompt)
        assertTrue(list.contains("Clermont-Ferrand"))
        assertTrue(list.contains("pharmacovigilance"))
        assertTrue(list.contains("effet indésirable"))
        assertTrue(list.contains("AMM"))
        assertTrue(list.contains("Sherpa-ONNX"))
    }

    @Test
    fun dropsPureChineseAndShortTokens() {
        val list = Hotwords.list("会议；a；Qualcomm Snapdragon 8 Elite")
        assertTrue(list.none { it.contains("会") })
        assertTrue(list.none { it == "a" })
        assertTrue(list.contains("Qualcomm Snapdragon 8 Elite"))
    }

    @Test
    fun joinsWithAsciiComma() {
        val s = Hotwords.extract("alpha beta, gamma delta")
        assertEquals("alpha beta,gamma delta", s)
    }

    @Test
    fun dedupesAndCapsAt60() {
        val many = (1..100).joinToString(";") { "terme$it" }
        val list = Hotwords.list(many)
        assertEquals(60, list.size)
        assertEquals(list.distinct().size, list.size)
    }

    @Test
    fun emptyPromptGivesEmptyList() {
        assertTrue(Hotwords.list("").isEmpty())
        assertEquals("", Hotwords.extract("   \n  "))
        assertEquals(0, Hotwords.count(""))
    }
}

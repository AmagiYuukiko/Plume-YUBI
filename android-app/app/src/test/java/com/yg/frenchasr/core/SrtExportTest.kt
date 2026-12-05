package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 双语 TXT / SRT 导出 */
class SrtExportTest {

    private val lines = listOf(
        FinalLine("f1", 0.0, 2.5, "Bonjour et bienvenue.", "你好，欢迎。", "", "Cohere", "fr", 380),
        FinalLine("f2", 2.5, 6.125, "Nous testons la reconnaissance vocale.", "我们正在测试语音识别。", "", "Cohere", "fr", 610)
    )

    @Test
    fun timestampFormat() {
        assertEquals("00:00:00,000", SrtExport.ts(0.0))
        assertEquals("00:00:01,500", SrtExport.ts(1.5))
        assertEquals("01:01:01,250", SrtExport.ts(3661.25))
        assertEquals("00:00:00,000", SrtExport.ts(-3.0))
    }

    @Test
    fun srtBilingualHasTwoLinesPerCue() {
        val srt = SrtExport.toSrt(lines, bilingual = true)
        assertTrue(srt.contains("1\n00:00:00,000 --> 00:00:02,500\nBonjour et bienvenue.\n你好，欢迎。"))
        assertTrue(srt.contains("2\n00:00:02,500 --> 00:00:06,125\nNous testons la reconnaissance vocale.\n我们正在测试语音识别。"))
    }

    @Test
    fun srtSourceOnlyWhenNotBilingual() {
        val srt = SrtExport.toSrt(lines, bilingual = false)
        assertTrue(srt.contains("Bonjour et bienvenue."))
        assertTrue(!srt.contains("你好，欢迎。"))
    }

    @Test
    fun txtBilingualInterleaves() {
        val txt = SrtExport.toTxt(lines, bilingual = true, header = "法语转写 · Cohere")
        val idxFr = txt.indexOf("Bonjour et bienvenue.")
        val idxZh = txt.indexOf("你好，欢迎。")
        assertTrue(txt.startsWith("法语转写 · Cohere"))
        assertTrue(idxFr in 1 until idxZh)
        assertTrue(txt.contains("Nous testons la reconnaissance vocale."))
    }

    @Test
    fun txtSkipsMissingTranslation() {
        val only = listOf(FinalLine("f9", 0.0, 1.0, "Phrase seule.", "", "", "Parakeet", "auto", 90))
        val txt = SrtExport.toTxt(only, bilingual = true)
        assertEquals(1, txt.trim().lines().count { it.isNotBlank() })
    }

    @Test
    fun rtfAndMemoryFormatting() {
        assertEquals("0.250", Fmt.rtf(250, 1.0))
        assertEquals("—", Fmt.rtf(0, 0.0))
        assertEquals("929 MB", Fmt.mb(974_000_000))
        assertTrue(Fmt.speed(1_500_000.0).contains("MB/s"))
        assertEquals("01:05", Fmt.clock(65.4))
    }
}

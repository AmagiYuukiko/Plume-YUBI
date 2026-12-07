package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 默认配置的回归位：改默认值等于改产品口径，必须有断言盯着。
 * - `autoTranslate = false`：卖点是「纯离线」，默认不该自动把文字发去云端；
 * - 老版本存下来的 JSON 里没有这个键时，也必须落到 false，不能靠「字段默认值」偶然一致。
 */
class SettingsDefaultsTest {

    @Test
    fun autoTranslateIsOffByDefault() {
        assertFalse(AsrSettings().autoTranslate)
        assertFalse(AsrSettings().sanitized().autoTranslate)
    }

    @Test
    fun legacyJsonWithoutAutoTranslateLandsOnFalse() {
        val legacy = """{"modelId":"canary-180m","threads":4,"language":"fr","targetLang":"zh"}"""
        assertFalse(AsrSettings.fromJson(legacy).autoTranslate)
    }

    @Test
    fun explicitAutoTranslateSurvivesRoundTrip() {
        val on = AsrSettings(autoTranslate = true)
        assertTrue(on.toJson().contains("\"autoTranslate\":true"))
        assertTrue(AsrSettings.fromJson(on.toJson()).autoTranslate)
        val off = AsrSettings(autoTranslate = false)
        assertFalse(AsrSettings.fromJson(off.toJson()).autoTranslate)
    }

    @Test
    fun blankJsonFallsBackToDefaults() {
        assertEquals(AsrSettings(), AsrSettings.fromJson(null))
        assertEquals(AsrSettings(), AsrSettings.fromJson(""))
        assertEquals(AsrSettings(), AsrSettings.fromJson("{坏掉的 json"))
    }

    @Test
    fun localEngineSizesMatchReadme() {
        // README 的第三方/性能表：OPUS-MT 282 MB、NLLB 1.1 GB。标签不许再写 130 / 620 MB。
        assertTrue(FreeTranslateParse.label(FreeTranslateParse.LOCAL_OPUS).contains("282 MB"))
        assertTrue(FreeTranslateParse.label(FreeTranslateParse.LOCAL_NLLB).contains("1.1 GB"))
        assertTrue(FreeTranslateParse.isLocal(FreeTranslateParse.LOCAL_OPUS))
        assertTrue(FreeTranslateParse.isLocal(FreeTranslateParse.LOCAL_NLLB))
        assertFalse(FreeTranslateParse.isLocal(FreeTranslateParse.GEMINI))
    }

    // ------------------------------------------------------------ 双语对话配置

    @Test
    fun bilingualIsOffByDefaultWithZhFrPair() {
        val s = AsrSettings()
        assertFalse(s.bilingualMode)
        assertEquals("zh", s.bilingualLangA)
        assertEquals("fr", s.bilingualLangB)
        assertEquals(BilingualConfig(false, "zh", "fr"), s.bilingualConfig)
    }

    @Test
    fun sanitizeKeepsBilingualPairDistinct() {
        // 两侧撞成同一语言：A 是 fr 时 B 改成 zh，其余改成 fr
        val sameFr = AsrSettings(bilingualLangA = "fr", bilingualLangB = "fr").sanitized()
        assertEquals("fr", sameFr.bilingualLangA)
        assertEquals("zh", sameFr.bilingualLangB)

        val sameZh = AsrSettings(bilingualLangA = "zh", bilingualLangB = "zh").sanitized()
        assertEquals("zh", sameZh.bilingualLangA)
        assertEquals("fr", sameZh.bilingualLangB)

        val sameEn = AsrSettings(bilingualLangA = "en", bilingualLangB = "en").sanitized()
        assertEquals("en", sameEn.bilingualLangA)
        assertEquals("fr", sameEn.bilingualLangB)
    }

    @Test
    fun sanitizeRejectsUnsupportedBilingualLangs() {
        val s = AsrSettings(bilingualLangA = "xx", bilingualLangB = "yy").sanitized()
        assertEquals("zh", s.bilingualLangA)
        assertEquals("fr", s.bilingualLangB)

        // 只有一侧非法时，合法的一侧必须原样保留
        val oneBad = AsrSettings(bilingualLangA = "ja", bilingualLangB = "yy").sanitized()
        assertEquals("ja", oneBad.bilingualLangA)
        assertEquals("fr", oneBad.bilingualLangB)
    }

    @Test
    fun bilingualConfigReflectsJsonRoundTrip() {
        val s = AsrSettings(bilingualMode = true, bilingualLangA = "fr", bilingualLangB = "en")
        assertTrue(s.toJson().contains("\"bilingualMode\":true"))
        val back = AsrSettings.fromJson(s.toJson())
        assertTrue(back.bilingualMode)
        assertEquals("fr", back.bilingualLangA)
        assertEquals("en", back.bilingualLangB)
        assertEquals(BilingualConfig(true, "fr", "en"), back.bilingualConfig)
    }

    @Test
    fun legacyJsonWithoutBilingualFieldsLandsOnDefaults() {
        val legacy = """{"modelId":"canary-180m","threads":4,"language":"fr","targetLang":"zh"}"""
        val back = AsrSettings.fromJson(legacy)
        assertFalse(back.bilingualMode)
        assertEquals("zh", back.bilingualLangA)
        assertEquals("fr", back.bilingualLangB)
    }

    @Test
    fun jsonWithDuplicateBilingualLangsIsRepairedOnLoad() {
        val json = """{"bilingualMode":true,"bilingualLangA":"fr","bilingualLangB":"fr"}"""
        val back = AsrSettings.fromJson(json)
        assertTrue(back.bilingualMode)
        assertEquals("fr", back.bilingualLangA)
        assertEquals("zh", back.bilingualLangB)
    }

    @Test
    fun srtFinalLineKeepsLegacyConstructorAndCarriesBilingualFields() {
        // 旧构造调用（9 个位置参数）必须继续编译并语义不变
        val legacy = FinalLine("f1", 0.0, 1.0, "Bonjour", "你好", "", "Cohere", "fr", 120)
        assertEquals("", legacy.targetLang)
        assertEquals("", legacy.speakerSide)
        val bilingual = legacy.copy(targetLang = "zh", speakerSide = "B")
        assertEquals("zh", bilingual.targetLang)
        assertEquals("B", bilingual.speakerSide)
        assertEquals(legacy.text, bilingual.text)
    }
}

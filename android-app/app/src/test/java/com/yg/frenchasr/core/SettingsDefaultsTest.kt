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
}

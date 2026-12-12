package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语言锁规则：与桌面端 effective_language 一致 */
class LangPolicyTest {

    @Test
    fun cohereAlwaysLocks() {
        val d = LangPolicy.effective(ModelKind.COHERE, lock = false, language = "fr")
        assertEquals("fr", d.language)
        assertTrue(d.lockSupported)
        assertTrue(d.note.contains("强制锁定"))
    }

    @Test
    fun whisperLockedUsesLanguage() {
        val d = LangPolicy.effective(ModelKind.WHISPER, lock = true, language = "de")
        assertEquals("de", d.language)
        assertTrue(d.lockSupported)
    }

    @Test
    fun whisperUnlockedIsAuto() {
        val d = LangPolicy.effective(ModelKind.WHISPER, lock = false, language = "de")
        assertEquals("", d.language)
        assertEquals("auto", LangPolicy.badge(ModelKind.WHISPER, false, "de"))
    }

    @Test
    fun qwenNeverLocks() {
        for (kind in listOf(ModelKind.QWEN)) {
            val d = LangPolicy.effective(kind, lock = true, language = "fr")
            assertEquals("", d.language)
            assertFalse(d.lockSupported)
            assertFalse(d.effectiveForEngine)
            assertEquals("auto", LangPolicy.badge(kind, true, "fr"))
        // Canary 四语恒锁；不支持的语言回落到法语
        assertEquals("fr", LangPolicy.effective(ModelKind.CANARY, true, "fr").language)
        assertEquals("fr", LangPolicy.effective(ModelKind.CANARY, true, "zh").language)
        assertTrue(LangPolicy.effective(ModelKind.CANARY, true, "zh").note.contains("回落"))
        assertEquals(listOf("fr", "en", "es", "de"), LangPolicy.langsFor(ModelKind.CANARY))
        assertTrue(LangPolicy.quickFor(ModelKind.CANARY).contains("fr"))
        }
    }

    @Test
    fun zipformerStreamIsAutoDetectWithoutLanguageLock() {
        assertTrue(LangPolicy.langsFor(ModelKind.ZIPFORMER_STREAM).isEmpty())
        assertTrue(LangPolicy.quickFor(ModelKind.ZIPFORMER_STREAM).isEmpty())
        assertFalse(LangPolicy.lockSupported(ModelKind.ZIPFORMER_STREAM))

        val d = LangPolicy.effective(ModelKind.ZIPFORMER_STREAM, lock = true, language = "fr")
        assertEquals("", d.language)
        assertFalse(d.lockSupported)
        assertFalse(d.effectiveForEngine)
        assertEquals("auto", LangPolicy.badge(ModelKind.ZIPFORMER_STREAM, true, "fr"))
        assertEquals("auto", LangPolicy.badge(ModelKind.ZIPFORMER_STREAM, false, "zh"))

        val s = AsrSettings(modelId = ModelSpecs.ZIPFORMER_STREAM.id, language = "zh", languageLock = true).sanitized()
        assertEquals("zipformer-stream", s.modelId)
        assertEquals(ModelKind.ZIPFORMER_STREAM, s.kind)
        assertEquals("", s.engineLanguage)
    }

    @Test
    fun cloudAsrIsAutoDetectWithoutLanguageLock() {
        assertTrue(LangPolicy.langsFor(ModelKind.CLOUD).isEmpty())
        assertFalse(LangPolicy.lockSupported(ModelKind.CLOUD))
        val d = LangPolicy.effective(ModelKind.CLOUD, lock = true, language = "fr")
        assertEquals("", d.language)
        assertFalse(d.lockSupported)
        assertEquals("auto", LangPolicy.badge(ModelKind.CLOUD, true, "fr"))

        val s = AsrSettings(modelId = ModelSpecs.CLOUD_GEMINI.id, language = "fr", languageLock = true).sanitized()
        assertEquals(ModelSpecs.CLOUD_GEMINI.id, s.modelId)
        assertEquals(ModelKind.CLOUD, s.kind)
        assertTrue(s.model.isCloud)
        assertEquals("", s.engineLanguage)
    }

    @Test
    fun blankLanguageFallsBackToFrench() {
        assertEquals("fr", LangPolicy.effective(ModelKind.COHERE, true, "").language)
    }

    @Test
    fun settingsDeriveEngineLanguage() {
        val cohere = AsrSettings(modelId = "cohere-2b", language = "ja", languageLock = true)
        assertEquals(ModelKind.COHERE, cohere.kind)
        assertEquals("ja", cohere.engineLanguage)

        val whisperAuto = AsrSettings(modelId = "whisper-turbo", language = "ja", languageLock = false)
        assertEquals("", whisperAuto.engineLanguage)

        val qwen = AsrSettings(modelId = "qwen3-asr", language = "ja", languageLock = true)
        assertEquals("", qwen.engineLanguage)
    }

    @Test
    fun settingsSanitizeClampsValues() {
        val s = AsrSettings(
            threads = 5,
            previewIntervalMs = 9999,
            vadThreshold = 5f,
            vadMinSilence = 9f,
            vadMaxSpeech = 100f,
            language = "xx",
            modelId = "nope"
        ).sanitized()
        assertEquals(4, s.threads)                       // 5 → 吸附到 4
        assertEquals(1500, s.previewIntervalMs)
        assertEquals(0.9f, s.vadThreshold, 0.0001f)
        assertEquals(1.5f, s.vadMinSilence, 0.0001f)
        assertEquals(25f, s.vadMaxSpeech, 0.0001f)
        assertEquals("fr", s.language)
        assertEquals(ModelSpecs.DEFAULT_ID, s.modelId)
    }

    @Test
    fun settingsJsonRoundTrip() {
        val s = AsrSettings(
            modelId = "whisper-turbo",
            threads = 8,
            rollingPreview = false,
            previewIntervalMs = 900,
            languageLock = false,
            language = "en",
            prompt = "Clermont-Ferrand",
            autoTranslate = false,
            targetLang = "ja",
            geminiModel = "gemini-2.5-pro",
            contextSentences = 7,
            proxyUrl = "http://127.0.0.1:7890"
        )
        val back = AsrSettings.fromJson(s.toJson())
        assertEquals(s.modelId, back.modelId)
        assertEquals(8, back.threads)
        assertFalse(back.rollingPreview)
        assertEquals(900, back.previewIntervalMs)
        assertFalse(back.languageLock)
        assertEquals("en", back.language)
        assertEquals("Clermont-Ferrand", back.prompt)
        assertFalse(back.autoTranslate)
        assertEquals("ja", back.targetLang)
        assertEquals("gemini-2.5-pro", back.geminiModel)
        assertEquals(7, back.contextSentences)
        assertEquals("http://127.0.0.1:7890", back.proxyUrl)
    }
}

package com.yg.frenchasr.asr

import com.yg.frenchasr.core.ModelKind
import com.yg.frenchasr.core.ModelSpecs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证引擎重建策略：Qwen 热词与 Cohere/Whisper 语言走 per-stream 不重建；Canary 语言与线程/模型变更必重建。 */
class SherpaEngineTest {

    @Test
    fun qwenHotwordChangeDoesNotRebuild() {
        assertFalse(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.QWEN.id,
                currentThreads = 4,
                currentLanguage = "",
                target = ModelSpecs.QWEN,
                threads = 4,
                language = ""
            )
        )
    }

    @Test
    fun canaryLanguageChangeMustRebuild() {
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.CANARY.id,
                currentThreads = 4,
                currentLanguage = "fr",
                target = ModelSpecs.CANARY,
                threads = 4,
                language = "en"
            )
        )
        assertFalse(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.CANARY.id,
                currentThreads = 4,
                currentLanguage = "fr",
                target = ModelSpecs.CANARY,
                threads = 4,
                language = "fr"
            )
        )
    }

    @Test
    fun cohereAndWhisperLanguageChangeDoesNotRebuild() {
        assertFalse(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.COHERE.id,
                currentThreads = 4,
                currentLanguage = "fr",
                target = ModelSpecs.COHERE,
                threads = 4,
                language = "en"
            )
        )
        assertFalse(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.WHISPER.id,
                currentThreads = 4,
                currentLanguage = "fr",
                target = ModelSpecs.WHISPER,
                threads = 4,
                language = ""
            )
        )
    }

    @Test
    fun modelOrThreadsOrUninitializedMustRebuild() {
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = false,
                currentModelId = ModelSpecs.QWEN.id,
                currentThreads = 4,
                currentLanguage = "",
                target = ModelSpecs.QWEN,
                threads = 4,
                language = ""
            )
        )
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.QWEN.id,
                currentThreads = 4,
                currentLanguage = "",
                target = ModelSpecs.QWEN,
                threads = 6,
                language = ""
            )
        )
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.QWEN.id,
                currentThreads = 4,
                currentLanguage = "",
                target = ModelSpecs.COHERE,
                threads = 4,
                language = "fr"
            )
        )
    }

    @Test
    fun transcribeResultDefaultsAndDestructuring() {
        val simple = TranscribeResult("Bonjour", 120L)
        assertEquals("", simple.detectedLang)

        val (text, ms, lang) = TranscribeResult("Salut", 85L, "fr")
        assertEquals("Salut", text)
        assertEquals(85L, ms)
        assertEquals("fr", lang)
    }

    @Test
    fun unreadyEngineTranscribeAndDetailedAgree() {
        val engine = SherpaEngine()
        assertEquals(TranscribeResult("", 0L, ""), engine.transcribeDetailed(FloatArray(0)))
        assertEquals(
            TranscribeResult("", 0L, ""),
            engine.transcribeDetailed(floatArrayOf(0.1f, -0.1f), languageOverride = "zh")
        )
        assertEquals("" to 0L, engine.transcribe(FloatArray(0)))
        assertEquals("" to 0L, engine.transcribe(floatArrayOf(0.1f, -0.1f)))
    }

    @Test
    fun cohereLanguageOverrideUsesPerStreamWithoutBlanking() {
        assertEquals("fr", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "fr", null))
        assertEquals("zh", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "fr", "zh"))
        assertEquals("fr", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "fr", ""))
        assertEquals("en", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "", "en"))
    }

    @Test
    fun cohereCoversBidirectionalZhFrEnPerStream() {
        assertEquals("zh", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "zh", null))
        assertEquals("fr", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "zh", "fr"))
        assertEquals("en", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "fr", "en"))
        assertEquals("zh", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "en", "zh"))
        assertEquals("fr", SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "en", "fr"))
    }

    @Test
    fun whisperLanguageOverrideSupportsAutoDetectEmptyString() {
        assertEquals("fr", SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "fr", null))
        assertEquals("zh", SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "fr", "zh"))
        assertEquals("", SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "fr", ""))
        assertEquals("", SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "", null))
        assertEquals("en", SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "", "en"))
    }

    @Test
    fun whisperBuildTimeLanguageIsAlwaysEmpty() {
        // 构建期一旦写死 "fr"，per-stream 的 "" 会被 C++ 当成未指定并回落 fr，
        // 双语自动检测 / 取消锁语言都会永远卡在法语。
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.WHISPER, "fr"))
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.WHISPER, "zh"))
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.WHISPER, ""))
    }

    @Test
    fun cohereAndCanaryBuildWithExplicitLanguageFallbackFrench() {
        assertEquals("fr", SherpaEngine.buildTimeLanguage(ModelKind.COHERE, ""))
        assertEquals("zh", SherpaEngine.buildTimeLanguage(ModelKind.COHERE, "zh"))
        assertEquals("en", SherpaEngine.buildTimeLanguage(ModelKind.CANARY, "en"))
        assertEquals("fr", SherpaEngine.buildTimeLanguage(ModelKind.CANARY, "  "))
        // Qwen 构建期不接语言参数
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.QWEN, "fr"))
    }

    @Test
    fun autoDetectNeverWritesLanguageOptionButLockedLanguageDoes() {
        assertFalse(
            SherpaEngine.shouldSetLanguageOption(
                SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "", null)
            )
        )
        assertFalse(
            SherpaEngine.shouldSetLanguageOption(
                SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "fr", "")
            )
        )
        assertFalse(SherpaEngine.shouldSetLanguageOption(null))
        assertFalse(SherpaEngine.shouldSetLanguageOption(""))

        assertTrue(
            SherpaEngine.shouldSetLanguageOption(
                SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "fr", null)
            )
        )
        assertTrue(
            SherpaEngine.shouldSetLanguageOption(
                SherpaEngine.resolveLanguageOption(ModelKind.WHISPER, "", "zh")
            )
        )
        assertTrue(
            SherpaEngine.shouldSetLanguageOption(
                SherpaEngine.resolveLanguageOption(ModelKind.COHERE, "fr", "en")
            )
        )
    }

    @Test
    fun canaryAndQwenIgnorePerStreamLanguageOverride() {
        assertNull(SherpaEngine.resolveLanguageOption(ModelKind.CANARY, "fr", "en"))
        assertNull(SherpaEngine.resolveLanguageOption(ModelKind.QWEN, "", "fr"))
        assertNull(SherpaEngine.resolveLanguageOption(null, "fr", "en"))
    }
}

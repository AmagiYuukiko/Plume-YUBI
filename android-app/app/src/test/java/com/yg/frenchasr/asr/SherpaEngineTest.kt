package com.yg.frenchasr.asr

import com.yg.frenchasr.core.ModelKind
import com.yg.frenchasr.core.ModelSpecs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 验证引擎重建策略：Qwen 热词与 Cohere/Whisper 语言走 per-stream 不重建；Canary 语言与线程/模型变更必重建。 */
class SherpaEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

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
        assertNull(SherpaEngine.resolveLanguageOption(ModelKind.ZIPFORMER_STREAM, "zh", "en"))
        assertNull(SherpaEngine.resolveLanguageOption(null, "fr", "en"))
    }

    @Test
    fun zipformerStreamRebuildAndBuildTimeLanguageRules() {
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.ZIPFORMER_STREAM, "fr"))
        assertEquals("", SherpaEngine.buildTimeLanguage(ModelKind.ZIPFORMER_STREAM, "zh"))
        assertFalse(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.ZIPFORMER_STREAM.id,
                currentThreads = 4,
                currentLanguage = "zh",
                target = ModelSpecs.ZIPFORMER_STREAM,
                threads = 4,
                language = "en"
            )
        )
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.ZIPFORMER_STREAM.id,
                currentThreads = 4,
                currentLanguage = "",
                target = ModelSpecs.ZIPFORMER_STREAM,
                threads = 6,
                language = ""
            )
        )
        assertTrue(
            SherpaEngine.needsRebuild(
                hasRecognizer = true,
                currentModelId = ModelSpecs.COHERE.id,
                currentThreads = 4,
                currentLanguage = "fr",
                target = ModelSpecs.ZIPFORMER_STREAM,
                threads = 4,
                language = ""
            )
        )
    }

    @Test
    fun resolveStreamingFilesPrefersInt8AndFallsBackToNonInt8() {
        val bothDir = tmp.newFolder("zip_both")
        File(bothDir, "tokens.txt").writeText("t")
        File(bothDir, "encoder-epoch-99-avg-1.onnx").writeText("fp32")
        File(bothDir, "encoder-epoch-99-avg-1.int8.onnx").writeText("int8")
        File(bothDir, "decoder-epoch-99-avg-1.onnx").writeText("fp32")
        File(bothDir, "decoder-epoch-99-avg-1.int8.onnx").writeText("int8")
        File(bothDir, "joiner-epoch-99-avg-1.onnx").writeText("fp32")
        File(bothDir, "joiner-epoch-99-avg-1.int8.onnx").writeText("int8")

        val pickedBoth = SherpaEngine.resolveStreamingFiles(bothDir)
        assertNotNull(pickedBoth)
        assertEquals("encoder-epoch-99-avg-1.int8.onnx", pickedBoth!!.encoder.name)
        assertEquals("decoder-epoch-99-avg-1.int8.onnx", pickedBoth.decoder.name)
        assertEquals("joiner-epoch-99-avg-1.int8.onnx", pickedBoth.joiner.name)

        val fp32OnlyDir = tmp.newFolder("zip_fp32")
        File(fp32OnlyDir, "tokens.txt").writeText("t")
        File(fp32OnlyDir, "encoder-epoch-12-avg-2.onnx").writeText("e")
        File(fp32OnlyDir, "decoder-epoch-12-avg-2.onnx").writeText("d")
        File(fp32OnlyDir, "joiner-epoch-12-avg-2.onnx").writeText("j")

        val pickedFp32 = SherpaEngine.resolveStreamingFiles(fp32OnlyDir)
        assertNotNull(pickedFp32)
        assertEquals("encoder-epoch-12-avg-2.onnx", pickedFp32!!.encoder.name)
        assertEquals("decoder-epoch-12-avg-2.onnx", pickedFp32.decoder.name)
        assertEquals("joiner-epoch-12-avg-2.onnx", pickedFp32.joiner.name)

        val emptyTokensDir = tmp.newFolder("zip_bad")
        File(emptyTokensDir, "tokens.txt").writeText("")
        File(emptyTokensDir, "encoder-epoch-99-avg-1.int8.onnx").writeText("e")
        File(emptyTokensDir, "decoder-epoch-99-avg-1.int8.onnx").writeText("d")
        File(emptyTokensDir, "joiner-epoch-99-avg-1.int8.onnx").writeText("j")
        assertNull(SherpaEngine.resolveStreamingFiles(emptyTokensDir))
    }

    @Test
    fun unreadyStreamingEngineStateAndStepResult() {
        val engine = SherpaEngine()
        assertFalse(engine.ready)
        assertFalse(engine.isStreaming)
        assertNull(engine.createOnlineStream())

        val step = OnlineStepResult("你好", true, 18L)
        val (text, ep, ms) = step
        assertEquals("你好", text)
        assertTrue(ep)
        assertEquals(18L, ms)
    }
}

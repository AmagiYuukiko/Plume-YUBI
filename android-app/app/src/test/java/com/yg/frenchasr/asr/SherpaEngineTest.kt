package com.yg.frenchasr.asr

import com.yg.frenchasr.core.ModelSpecs
import org.junit.Assert.assertFalse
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
}

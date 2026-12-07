package com.yg.frenchasr.asr

import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.SpeakerSide
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineTest {

    @Test
    fun tailWindowReturnsAllSamplesWhenWithinLimit() {
        val chunks = listOf(
            floatArrayOf(1f, 2f, 3f),
            floatArrayOf(4f, 5f),
            floatArrayOf(6f, 7f, 8f, 9f),
        )
        assertArrayEquals(
            floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f),
            Pipeline.tailWindow(chunks, maxSamples = 16),
            0f,
        )
    }

    @Test
    fun tailWindowCropsHeadAndSplitsMidChunkCleanly() {
        val chunks = listOf(
            floatArrayOf(1f, 2f, 3f, 4f),
            floatArrayOf(5f, 6f, 7f),
            floatArrayOf(8f, 9f),
        )
        // 总长 9，取最后 4 个 -> 跳过前 5 个（第 1 块全跳过，第 2 块跳过 1 个）
        assertArrayEquals(
            floatArrayOf(6f, 7f, 8f, 9f),
            Pipeline.tailWindow(chunks, maxSamples = 4),
            0f,
        )
    }

    @Test
    fun tailWindowEnforcesSixSecondCapOnLongSpeech() {
        // 模拟 15 秒语音（150 个 100ms 分片，每片 1600 samples = 240,000 samples）
        val chunks = (0 until 150).map { idx ->
            FloatArray(1600) { pos -> (idx * 1600 + pos).toFloat() }
        }
        val window = Pipeline.tailWindow(chunks)
        assertEquals(Pipeline.MAX_PREVIEW_SAMPLES, window.size)
        assertEquals(96_000, window.size)
        assertEquals((240_000 - 96_000).toFloat(), window.first(), 0f)
        assertEquals(239_999f, window.last(), 0f)
    }

    @Test
    fun tailWindowHandlesEmptyInputs() {
        assertEquals(0, Pipeline.tailWindow(emptyList()).size)
        assertEquals(0, Pipeline.tailWindow(listOf(FloatArray(0))).size)
        assertEquals(0, Pipeline.tailWindow(listOf(floatArrayOf(1f, 2f)), maxSamples = 0).size)
    }

    @Test
    fun previewIsBlockedWhileAnyFinalIsPending() {
        assertTrue(Pipeline.canRunPreview(running = true, speaking = true, previewBusy = false, pendingFinals = 0))
        assertFalse(Pipeline.canRunPreview(running = true, speaking = true, previewBusy = false, pendingFinals = 1))
        assertFalse(Pipeline.canRunPreview(running = true, speaking = true, previewBusy = false, pendingFinals = 3))
        assertFalse(Pipeline.canRunPreview(running = true, speaking = true, previewBusy = true, pendingFinals = 0))
        assertFalse(Pipeline.canRunPreview(running = true, speaking = false, previewBusy = false, pendingFinals = 0))
        assertFalse(Pipeline.canRunPreview(running = false, speaking = true, previewBusy = false, pendingFinals = 0))
    }

    @Test
    fun listenerOnFinalDetailedFallsBackToOnFinal() {
        val finals = mutableListOf<List<Any>>()
        val infos = mutableListOf<String>()
        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
                finals += listOf(text, startSec, endSec, ms)
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) { infos += msg }
        }

        Pipeline.dispatchFinal(listener, TranscribeResult("Bonjour", 120L, "fr"), 1.0, 2.5)
        assertEquals(1, finals.size)
        assertEquals(listOf("Bonjour", 1.0, 2.5, 120L), finals[0])
        assertEquals(1, infos.size)
        assertTrue(infos[0].startsWith("final 120ms RTF "))
    }

    @Test
    fun listenerCanOverrideOnFinalDetailedToReceiveDetectedLang() {
        val legacyCalls = mutableListOf<String>()
        val detailedCalls = mutableListOf<List<Any>>()
        val infos = mutableListOf<String>()
        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
                legacyCalls += text
            }
            override fun onFinalDetailed(
                text: String,
                startSec: Double,
                endSec: Double,
                ms: Long,
                detectedLang: String
            ) {
                detailedCalls += listOf(text, startSec, endSec, ms, detectedLang)
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) { infos += msg }
        }

        Pipeline.dispatchFinal(listener, TranscribeResult("你好", 90L, "zh"), 0.5, 2.0)
        assertTrue(legacyCalls.isEmpty())
        assertEquals(1, detailedCalls.size)
        assertEquals(listOf("你好", 0.5, 2.0, 90L, "zh"), detailedCalls[0])
        assertEquals(1, infos.size)
    }

    @Test
    fun dispatchFinalSkipsBlankTextButStillReportsInfo() {
        val detailedCalls = mutableListOf<String>()
        val infos = mutableListOf<String>()
        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) = Unit
            override fun onFinalDetailed(
                text: String,
                startSec: Double,
                endSec: Double,
                ms: Long,
                detectedLang: String
            ) {
                detailedCalls += text
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) { infos += msg }
        }

        Pipeline.dispatchFinal(listener, TranscribeResult("   ", 15L, "fr"), 0.0, 1.0)
        assertTrue(detailedCalls.isEmpty())
        assertEquals(1, infos.size)
    }

    @Test
    fun languageOverridePropertyIsVolatileAndNullable() {
        val field = Pipeline::class.java.getDeclaredField("languageOverride")
        assertTrue(Modifier.isVolatile(field.modifiers))
        assertEquals(String::class.java, field.type)
    }

    @Test
    fun speakerSidePropertyIsVolatileAndNullable() {
        val field = Pipeline::class.java.getDeclaredField("speakerSide")
        assertTrue(Modifier.isVolatile(field.modifiers))
        assertEquals(SpeakerSide::class.java, field.type)
        assertFalse(field.type.isPrimitive)
    }

    // ---------------------------------------------------------------- 切说话人竞态

    @Test
    fun switchSpeakerFlushesOldSideBeforePublishingNewSide() {
        var flushedWith: Pair<String?, SpeakerSide?>? = null
        var flushCount = 0
        val (lang, side) = Pipeline.switchSpeakerState(
            oldLanguageOverride = "fr",
            oldSide = SpeakerSide.B,
            newLanguageOverride = "zh",
            newSide = SpeakerSide.A
        ) { l, s ->
            flushCount++
            flushedWith = l to s
        }
        assertEquals(1, flushCount)
        // flush 时刻必须还能看到旧语种 / 旧说话人，旧段音频才不会被错归到新侧
        assertEquals("fr", flushedWith!!.first)
        assertEquals(SpeakerSide.B, flushedWith!!.second)
        // 新状态在 flush 之后才生效
        assertEquals("zh", lang)
        assertEquals(SpeakerSide.A, side)
    }

    @Test
    fun switchSpeakerHandlesNullOldStateAndNullNewState() {
        var sawNullOld = false
        val (lang, side) = Pipeline.switchSpeakerState(
            oldLanguageOverride = null,
            oldSide = null,
            newLanguageOverride = "en",
            newSide = SpeakerSide.A
        ) { l, s ->
            sawNullOld = l == null && s == null
        }
        assertTrue(sawNullOld)
        assertEquals("en", lang)
        assertEquals(SpeakerSide.A, side)

        val (backLang, backSide) = Pipeline.switchSpeakerState(
            oldLanguageOverride = "en",
            oldSide = SpeakerSide.A,
            newLanguageOverride = null,
            newSide = null
        ) { _, _ -> }
        assertNull(backLang)
        assertNull(backSide)
    }

    // ---------------------------------------------------------------- capturedSide 透传

    @Test
    fun dispatchFinalPassesCapturedSideToSixArgCallback() {
        val calls = mutableListOf<List<Any?>>()
        val infos = mutableListOf<String>()
        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
                throw AssertionError("覆盖了 6 参回调就不该再回落到 5 参")
            }
            override fun onFinalDetailed(
                text: String,
                startSec: Double,
                endSec: Double,
                ms: Long,
                detectedLang: String,
                capturedSide: SpeakerSide?
            ) {
                calls += listOf(text, startSec, endSec, ms, detectedLang, capturedSide)
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) { infos += msg }
        }

        Pipeline.dispatchFinal(listener, TranscribeResult("Bonjour", 120L, "fr"), 1.0, 2.5, SpeakerSide.B)
        assertEquals(1, calls.size)
        assertEquals(listOf("Bonjour", 1.0, 2.5, 120L, "fr", SpeakerSide.B), calls[0])
        assertEquals(1, infos.size)
    }

    @Test
    fun capturedSideFallsBackThroughFiveArgAndFourArgOverloads() {
        // 只实现 5 参 detailed 回调：6 参默认实现要把 capturedSide 丢掉并转给 5 参
        val detailed = mutableListOf<List<Any?>>()
        val listener5 = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) = Unit
            override fun onFinalDetailed(
                text: String,
                startSec: Double,
                endSec: Double,
                ms: Long,
                detectedLang: String
            ) {
                detailed += listOf(text, startSec, endSec, ms, detectedLang)
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) = Unit
        }
        Pipeline.dispatchFinal(listener5, TranscribeResult("你好", 90L, "zh"), 0.5, 2.0, SpeakerSide.A)
        assertEquals(listOf("你好", 0.5, 2.0, 90L, "zh"), detailed[0])

        // 只实现旧的 4 参 onFinal：6 参 → 5 参 → onFinal 一路回落
        val legacy = mutableListOf<List<Any?>>()
        val listener4 = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) = Unit
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
                legacy += listOf(text, startSec, endSec, ms)
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) = Unit
        }
        Pipeline.dispatchFinal(listener4, TranscribeResult("Salut", 80L, "fr"), 2.0, 3.0, SpeakerSide.B)
        assertEquals(listOf("Salut", 2.0, 3.0, 80L), legacy[0])
    }

    // ---------------------------------------------------------------- suppressPreview 批处理模式

    private class FakeVadAdapter : VadAdapter {
        var speechDetected = false
        val queue = ArrayDeque<VadSegment>()
        val pendingOnFlush = ArrayDeque<VadSegment>()
        var popWipesFront = true

        override fun acceptWaveform(samples: FloatArray) = Unit
        override fun isSpeechDetected(): Boolean = speechDetected
        override fun empty(): Boolean = queue.isEmpty()
        override fun front(): VadSegment? = queue.firstOrNull()
        override fun pop() {
            val head = queue.removeFirstOrNull() ?: return
            if (popWipesFront) {
                // 模拟 sherpa-onnx C++ VAD pop() 释放底层内存（PITFALLS #3）
                head.samples.fill(0f)
            }
        }
        override fun flush() {
            while (pendingOnFlush.isNotEmpty()) {
                queue.addLast(pendingOnFlush.removeFirst())
            }
        }
        override fun reset() {
            queue.clear()
            pendingOnFlush.clear()
            speechDetected = false
        }
    }

    @Test
    fun suppressPreviewPropertyIsVolatileBoolean() {
        val field = Pipeline::class.java.getDeclaredField("suppressPreview")
        assertTrue(Modifier.isVolatile(field.modifiers))
        assertEquals(Boolean::class.javaPrimitiveType, field.type)
    }

    @Test
    fun canRunPreviewReturnsFalseWhenSuppressed() {
        assertFalse(
            Pipeline.canRunPreview(
                running = true,
                speaking = true,
                previewBusy = false,
                pendingFinals = 0,
                suppressPreview = true
            )
        )
    }

    @Test
    fun suppressPreviewBlocksDraftsAndDraftBufferingWhileProducingAllFinals() {
        val vad = FakeVadAdapter()
        val settings = AsrSettings(rollingPreview = true, previewIntervalMs = 200, minPreviewSec = 0.2)
        val drafts = CopyOnWriteArrayList<String>()
        val finals = CopyOnWriteArrayList<Pair<String, Float>>()
        val twoFinalsLatch = CountDownLatch(2)

        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) {
                drafts += text
            }
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) {
                finals += text to 0f
                twoFinalsLatch.countDown()
            }
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) = Unit
        }

        val inferCalls = CopyOnWriteArrayList<Float>()
        val pipeline = Pipeline(vad, settings, listener) { samples, _ ->
            val peak = samples.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
            inferCalls += peak
            TranscribeResult("seg-${inferCalls.size}", 10L, "fr")
        }

        pipeline.suppressPreview = true
        pipeline.start()
        try {
            // 1. 说话中喂入 1600*6 = 9600 samples（远超 minPreviewSec=0.2s），不应累积草稿缓冲，也不应触发草稿
            vad.speechDetected = true
            val speechChunk = ShortArray(1600) { 12000 }
            repeat(6) {
                pipeline.accept(speechChunk)
            }
            assertEquals("suppressPreview=true 时不应向 chunks 累积草稿缓冲", 0, pipeline.bufferedSampleCount())

            pipeline.tickPreview()
            Thread.sleep(60)
            assertTrue("suppressPreview=true 时不应触发草稿回调", drafts.isEmpty())
            assertTrue("suppressPreview=true 时不应调用草稿推理", inferCalls.isEmpty())

            // 2. VAD 吐出完整语音段（即使 pop() 会清零数组，也应先拷贝再 pop 并正常产出定稿）
            vad.queue.addLast(VadSegment(start = 0L, samples = FloatArray(4800) { 0.4f }))
            pipeline.accept(ShortArray(1600) { 100 })

            // 3. 结束时通过 flush() 吐出尾段
            vad.pendingOnFlush.addLast(VadSegment(start = 16000L, samples = FloatArray(3600) { 0.6f }))
            pipeline.flush()

            assertTrue("两条定稿应正常产出", twoFinalsLatch.await(3, TimeUnit.SECONDS))
            assertEquals(2, finals.size)
            assertEquals("seg-1", finals[0].first)
            assertEquals("seg-2", finals[1].first)
            // 验证 PITFALLS #3：传给推理的样本在 pop() 清零前已经被正确拷贝
            assertEquals(0.4f, inferCalls[0], 1e-4f)
            assertEquals(0.6f, inferCalls[1], 1e-4f)
            assertTrue("全程不应出现任何草稿", drafts.isEmpty())
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun rollingPreviewProducesDraftWhenNotSuppressed() {
        val vad = FakeVadAdapter()
        val settings = AsrSettings(rollingPreview = true, previewIntervalMs = 5000, minPreviewSec = 0.2)
        val drafts = CopyOnWriteArrayList<String>()
        val draftLatch = CountDownLatch(1)

        val listener = object : Pipeline.Listener {
            override fun onDraft(text: String, ms: Long, audioSec: Double) {
                drafts += text
                draftLatch.countDown()
            }
            override fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long) = Unit
            override fun onLevel(level: Float, speaking: Boolean) = Unit
            override fun onInfo(msg: String) = Unit
        }

        val pipeline = Pipeline(vad, settings, listener) { _, _ ->
            TranscribeResult("Bonjour", 12L, "fr")
        }

        pipeline.suppressPreview = false
        pipeline.start()
        try {
            vad.speechDetected = true
            repeat(3) {
                pipeline.accept(ShortArray(1600) { 8000 })
            }
            assertEquals(4800, pipeline.bufferedSampleCount())
            pipeline.tickPreview()
            assertTrue("未抑制草稿时 tickPreview 应触发 onDraft", draftLatch.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("Bonjour"), drafts.toList())
        } finally {
            pipeline.stop()
        }
    }
}

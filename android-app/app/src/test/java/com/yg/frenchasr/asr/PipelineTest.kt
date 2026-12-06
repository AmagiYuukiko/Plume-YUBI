package com.yg.frenchasr.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}

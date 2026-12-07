package com.yg.frenchasr.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class FileStreamerTest {

    /** 构造标准 PCM16 WAV 字节流（用于单测验证流式读取与解析）。 */
    private fun buildPcm16Wav(rate: Int, channels: Int, frames: Int, fillSample: (frame: Int, ch: Int) -> Short): ByteArray {
        val dataBytes = frames * channels * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(channels.toShort())
        bb.putInt(rate)
        bb.putInt(rate * channels * 2)
        bb.putShort((channels * 2).toShort())
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                bb.putShort(fillSample(f, c))
            }
        }
        return bb.array()
    }

    /** 构造任意位深（PCM 8/16/24/32 或 IEEE float32）且可前置未知块（如 JUNK）的 WAV。 */
    private fun buildWav(
        rate: Int,
        channels: Int,
        bits: Int,
        audioFormat: Int = 1,
        junkPayload: ByteArray? = null,
        dataBytes: ByteArray
    ): ByteArray {
        val extraJunk = if (junkPayload != null) 8 + junkPayload.size + (junkPayload.size and 1) else 0
        val totalSize = 4 + extraJunk + 24 + 8 + dataBytes.size
        val bb = ByteBuffer.allocate(8 + totalSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(totalSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        if (junkPayload != null) {
            bb.put("JUNK".toByteArray(Charsets.US_ASCII))
            bb.putInt(junkPayload.size)
            bb.put(junkPayload)
            if ((junkPayload.size and 1) != 0) bb.put(0)
        }
        val blockAlign = channels * (bits / 8)
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(audioFormat.toShort())
        bb.putShort(channels.toShort())
        bb.putInt(rate)
        bb.putInt(rate * blockAlign)
        bb.putShort(blockAlign.toShort())
        bb.putShort(bits.toShort())
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes.size)
        bb.put(dataBytes)
        return bb.array()
    }

    private class CountingInputStream(
        private val delegate: InputStream,
        private val maxBytesPerRead: Int = Int.MAX_VALUE
    ) : InputStream() {
        var bytesRead = 0
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val maxRead = minOf(maxBytesPerRead, len)
            val n = delegate.read(b, off, maxRead)
            if (n > 0) bytesRead += n
            return n
        }
    }

    @Test
    fun stereoMediaCodecSamplesAreDownmixedBeforeResample() {
        // 模拟 MediaCodec 输出：1 秒 48 kHz 双声道交织 PCM（96,000 floats），左声道 +0.6、右声道 -0.2 → 单声道应为 +0.2
        val rate = 48_000
        val channels = 2
        val interleaved = FloatArray(rate * channels) { idx -> if (idx % 2 == 0) 0.6f else -0.2f }
        val decoded = FileStreamer.toDecoded16k("stereo.mp3", rate, channels, interleaved)

        assertEquals(rate, decoded.sourceRate)
        assertEquals(channels, decoded.sourceChannels)
        assertEquals(16_000, decoded.samples16k.size)
        assertEquals(1.0, decoded.durationSec, 1e-3)
        // 验证混音后的幅度（0.2 * 32767 ≈ 6553），若漏混声道会出现 32000 样本且 L/R 剧烈震荡
        val mid = decoded.samples16k[8_000].toInt()
        assertTrue("立体声下混后中段采样应接近 +6553，实际=$mid", mid in 6500..6600)
    }

    @Test
    fun nonWavStreamOnlyReadsFourBytesBeforeFallingBackToMediaCodec() {
        val fakeLargeMp3 = ByteArray(256 * 1024) { 0x55 }
        "ID3\u0003".toByteArray(Charsets.US_ASCII).copyInto(fakeLargeMp3, 0)
        val counting = CountingInputStream(ByteArrayInputStream(fakeLargeMp3))

        val wav = FileStreamer.tryReadWav(counting)
        assertNull(wav)
        assertEquals(4, counting.bytesRead)
    }

    @Test
    fun nonWaveRiffContainerStopsAfterHeaderWithoutReadingWholeStream() {
        val fakeAvi = ByteArray(128 * 1024)
        "RIFF\u0000\u0010\u0000\u0000AVI ".toByteArray(Charsets.US_ASCII).copyInto(fakeAvi, 0)
        val counting = CountingInputStream(ByteArrayInputStream(fakeAvi))

        val wav = FileStreamer.tryReadWav(counting)
        assertNull(wav)
        assertEquals(12, counting.bytesRead)
    }

    @Test
    fun tryReadWavParsesChunkedPcm16StreamCorrectly() {
        val wavBytes = buildPcm16Wav(rate = 44_100, channels = 2, frames = 4_410) { _, ch ->
            if (ch == 0) 16384 else 0
        }
        // 故意每次只返回 1 字节，验证 readFully 不会在流式读魔数时截断
        val slowStream = CountingInputStream(ByteArrayInputStream(wavBytes), maxBytesPerRead = 1)
        val raw = FileStreamer.tryReadWav(slowStream)
        assertNotNull(raw)
        assertEquals(44_100, raw!!.rate)
        assertEquals(2, raw.channels)
        assertEquals(4_410 * 2, raw.samples.size)

        val decoded = FileStreamer.toDecoded16k("test.wav", raw.rate, raw.channels, raw.samples)
        assertEquals(0.1, decoded.durationSec, 0.01)
    }

    @Test
    fun tryParseWavRejectsMalformedHeaders() {
        assertNull(FileStreamer.tryParseWav(ByteArray(16)))
        val bad = buildPcm16Wav(rate = 16_000, channels = 1, frames = 100) { _, _ -> 0 }
        // 把 channels 改成 0
        bad[22] = 0
        bad[23] = 0
        assertNull(FileStreamer.tryParseWav(bad))
    }

    @Test
    fun audioTrackOnlyEnablesForRealtimeSpeedAndIntervalIsSafe() {
        assertTrue(FileStreamer.shouldPlayTrack(playAudio = true, speed = 1.0))
        assertFalse(FileStreamer.shouldPlayTrack(playAudio = false, speed = 1.0))
        assertFalse(FileStreamer.shouldPlayTrack(playAudio = true, speed = 2.0))
        assertFalse(FileStreamer.shouldPlayTrack(playAudio = true, speed = 4.0))
        assertFalse(FileStreamer.shouldPlayTrack(playAudio = true, speed = 0.0))

        assertTrue(FileStreamer.isFastBatchMode(fastBatch = true, speed = 1.0))
        assertTrue(FileStreamer.isFastBatchMode(fastBatch = false, speed = 0.0))
        assertTrue(FileStreamer.isFastBatchMode(fastBatch = false, speed = -1.0))
        assertFalse(FileStreamer.isFastBatchMode(fastBatch = false, speed = 1.0))

        assertEquals(100L, FileStreamer.chunkIntervalMs(1.0))
        assertEquals(50L, FileStreamer.chunkIntervalMs(2.0))
        assertEquals(25L, FileStreamer.chunkIntervalMs(4.0))
        assertEquals(400L, FileStreamer.chunkIntervalMs(0.0)) // 极小速度被安全钳位，不除零
    }

    // ---------------------------------------------------------------- StreamingResampler

    @Test
    fun streamingResamplerPassthroughIsZeroCopyWhenRatesMatch() {
        val resampler = StreamingResampler(16_000, 16_000)
        val input = floatArrayOf(0.1f, -0.2f, 0.3f, -0.4f)
        val out = resampler.process(input)
        assertSame(input, out)

        val slice = resampler.process(input, offset = 1, length = 2)
        assertArrayEquals(floatArrayOf(-0.2f, 0.3f), slice, 0f)
    }

    @Test
    fun streamingResamplerPreservesPhaseContinuityAcrossChunks() {
        for (rate in intArrayOf(44_100, 48_000)) {
            val totalSamples = rate // 1.0 秒连续正弦波（440 Hz）
            val signal = FloatArray(totalSamples) { i ->
                sin(2.0 * PI * 440.0 * i / rate).toFloat()
            }
            val whole = Dsp.resample(signal, rate, 16_000)

            val resampler = StreamingResampler(rate, 16_000)
            val chunked = ArrayList<Float>(16_500)
            val sizes = intArrayOf(1, 17, 313, 1024, 4410)
            var off = 0
            var step = 0
            while (off < signal.size) {
                val len = minOf(sizes[step % sizes.size], signal.size - off)
                val part = resampler.process(signal, off, len)
                for (v in part) chunked.add(v)
                off += len
                step++
            }

            assertEquals("[$rate] 分块重采样总样本数应与整段一致", whole.size, chunked.size)
            var maxDiff = 0f
            for (i in whole.indices) {
                val d = abs(whole[i] - chunked[i])
                if (d > maxDiff) maxDiff = d
            }
            assertTrue("[$rate] 跨块相位连续误差过大 maxDiff=$maxDiff", maxDiff < 1e-4f)
        }
    }

    @Test
    fun streamingResamplerResetAndUpsamplingWorkAcrossSingleSampleBoundaries() {
        val up = StreamingResampler(16_000, 48_000)
        val src = FloatArray(32) { i -> sin(2.0 * PI * 500.0 * i / 16_000.0).toFloat() }

        val first = ArrayList<Float>()
        for (i in src.indices) {
            for (v in up.process(src, offset = i, length = 1)) first.add(v)
        }
        assertTrue(first.size >= 90)
        // 检查单步差分平滑，无边界跳变
        for (i in 1 until first.size) {
            assertTrue("上采样相邻差分过大：${abs(first[i] - first[i - 1])}", abs(first[i] - first[i - 1]) < 0.1f)
        }

        up.reset()
        val second = ArrayList<Float>()
        for (i in src.indices) {
            for (v in up.process(src, offset = i, length = 1)) second.add(v)
        }
        assertEquals(first, second)
    }

    // ---------------------------------------------------------------- 流式 WAV 解码

    @Test
    fun streamWavInputStreamDecodesMultiChunkStereo48kWithResampling() {
        val rate = 48_000
        val channels = 2
        val frames = rate * 2 // 2.0 秒，384 KB > 20 次 16 KB 分块读
        val wav = buildPcm16Wav(rate, channels, frames) { f, ch ->
            val mono = sin(2.0 * PI * 300.0 * f / rate)
            // 左声道 = mono + 0.3，右声道 = mono - 0.3 -> 下混后刚好抵消偏置，纯 mono 正弦波
            val v = if (ch == 0) mono * 0.5 + 0.3 else mono * 0.5 - 0.3
            (v * 32767.0).toInt().toShort()
        }

        // 故意每 read 最多返回 777 字节（不是 4 字节 frameAlign 的倍数），测跨块 carry 与拼包
        val stream = CountingInputStream(ByteArrayInputStream(wav), maxBytesPerRead = 777)
        var meta: FileStreamer.StreamMeta? = null
        val chunks = mutableListOf<ShortArray>()
        val progresses = mutableListOf<Double>()
        var sleepCount = 0

        val handled = FileStreamer.streamWavInputStream(
            input = stream,
            displayName = "multi_48k.wav",
            speed = 1.0,
            fastBatch = true,
            sleepFn = { sleepCount++ },
            onMeta = { meta = it },
            onChunk = { chunks += it },
            onProgress = { progresses += it }
        )

        assertTrue(handled)
        assertEquals(0, sleepCount)
        assertNotNull(meta)
        assertEquals("multi_48k.wav", meta!!.displayName)
        assertEquals(48_000, meta!!.sourceRate)
        assertEquals(2, meta!!.sourceChannels)
        assertEquals(2.0, meta!!.durationSec, 1e-3)

        val totalOut = chunks.sumOf { it.size }
        assertEquals(32_000, totalOut)
        assertEquals(20, chunks.size)
        assertTrue(chunks.all { it.size == FileStreamer.CHUNK_SAMPLES })
        assertEquals(1.0, progresses.last(), 1e-6)
        assertTrue(progresses.zipWithNext().all { (a, b) -> b >= a })

        // 验证第 10 块（跨越多次 16 KB 读边界）仍保持正确幅度（0.5 * 32767 ≈ 16383）
        val merged = ShortArray(totalOut)
        var off = 0
        for (c in chunks) { c.copyInto(merged, off); off += c.size }
        for (i in 100 until merged.size - 100) {
            val expected = (sin(2.0 * PI * 300.0 * i / 16_000.0) * 0.5 * 32767.0).toFloat()
            assertTrue("index=$i diff=${abs(merged[i] - expected)}", abs(merged[i] - expected) < 600f)
        }
    }

    @Test
    fun streamWavInputStreamSupports8Bit24Bit32BitFloat32AndUnknownChunks() {
        val rate = 44_100
        val frames = 4_410 // 0.1s -> 1600 samples @ 16k
        val expectedVal = 0.5f

        // 1) PCM 8-bit（无符号，0.5 ≈ 128 + 64 = 192）
        val pcm8 = ByteArray(frames) { 192.toByte() }
        val wav8 = buildWav(rate, channels = 1, bits = 8, audioFormat = 1, junkPayload = byteArrayOf(1, 2, 3), dataBytes = pcm8)

        // 2) PCM 24-bit（含奇数字节 JUNK 块，测对齐与符号扩展；测试 -0.5f）
        val pcm24 = ByteArray(frames * 3)
        val raw24Neg = (-0.5f * 8388608f).toInt()
        for (i in 0 until frames) {
            pcm24[i * 3] = (raw24Neg and 0xFF).toByte()
            pcm24[i * 3 + 1] = ((raw24Neg ushr 8) and 0xFF).toByte()
            pcm24[i * 3 + 2] = ((raw24Neg ushr 16) and 0xFF).toByte()
        }
        val wav24 = buildWav(rate, channels = 1, bits = 24, audioFormat = 1, junkPayload = byteArrayOf(9, 8, 7, 6, 5), dataBytes = pcm24)

        // 3) PCM 32-bit int
        val bb32 = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        val raw32 = (expectedVal * 2147483647.0).toInt()
        repeat(frames) { bb32.putInt(raw32) }
        val wav32 = buildWav(rate, channels = 1, bits = 32, audioFormat = 1, dataBytes = bb32.array())

        // 4) IEEE float32（format=3, bits=32）
        val bbf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { bbf.putFloat(-0.25f) }
        val wavF32 = buildWav(rate, channels = 1, bits = 32, audioFormat = 3, dataBytes = bbf.array())

        fun decodeStreaming(wav: ByteArray): ShortArray {
            val out = mutableListOf<ShortArray>()
            val ok = FileStreamer.streamWavInputStream(
                input = CountingInputStream(ByteArrayInputStream(wav), maxBytesPerRead = 5),
                displayName = "fmt.wav",
                speed = 0.0, // speed <= 0.0 也走极速批处理
                onChunk = { out += it }
            )
            assertTrue(ok)
            return out.flatMap { it.toList() }.toShortArray()
        }

        val s8 = decodeStreaming(wav8)
        val s24 = decodeStreaming(wav24)
        val s32 = decodeStreaming(wav32)
        val sf32 = decodeStreaming(wavF32)

        assertEquals(1600, s8.size)
        assertEquals(1600, s24.size)
        assertEquals(1600, s32.size)
        assertEquals(1600, sf32.size)
        assertEquals((0.5f * 32767f).toInt(), s8[800].toInt())
        assertEquals((-0.5f * 32767f).toInt(), s24[800].toInt())
        assertEquals((0.5f * 32767f).toInt(), s32[800].toInt())
        assertEquals((-0.25f * 32767f).toInt(), sf32[800].toInt())
    }

    @Test
    fun streamWavInputStreamFastBatchNeverSleepsAndSupportsImmediateCancel() {
        val wav = buildPcm16Wav(rate = 16_000, channels = 1, frames = 16_000 * 5) { f, _ ->
            (f % 1000).toShort()
        }

        // fastBatch=false + speed=1.0 时确实会调用 sleepFn
        var realtimeSleeps = 0
        val realtimeChunks = mutableListOf<ShortArray>()
        FileStreamer.streamWavInputStream(
            input = ByteArrayInputStream(wav),
            displayName = "rt.wav",
            speed = 1.0,
            fastBatch = false,
            sleepFn = { realtimeSleeps++ },
            onChunk = { realtimeChunks += it }
        )
        assertEquals(50, realtimeChunks.size)
        assertTrue(realtimeSleeps > 0)

        // fastBatch=true 时绝不 sleep
        var fastSleeps = 0
        val fastChunks = mutableListOf<ShortArray>()
        FileStreamer.streamWavInputStream(
            input = ByteArrayInputStream(wav),
            displayName = "fast.wav",
            speed = 1.0,
            fastBatch = true,
            sleepFn = { fastSleeps++ },
            onChunk = { fastChunks += it }
        )
        assertEquals(50, fastChunks.size)
        assertEquals(0, fastSleeps)

        // 中途取消：收到第 3 片后 isRunning 变 false，立即中断并不报告 1.0 完成进度
        val cancelledChunks = mutableListOf<ShortArray>()
        val progresses = mutableListOf<Double>()
        var running = true
        FileStreamer.streamWavInputStream(
            input = ByteArrayInputStream(wav),
            displayName = "cancel.wav",
            speed = 1.0,
            fastBatch = true,
            isRunning = { running },
            onChunk = {
                cancelledChunks += it
                if (cancelledChunks.size >= 3) running = false
            },
            onProgress = { progresses += it }
        )
        assertEquals(3, cancelledChunks.size)
        assertFalse(progresses.any { it >= 1.0 })
    }

    @Test
    fun streamWavInputStreamReturnsFalseOnNonWavWithoutInvokingMeta() {
        val mp3 = ByteArray(64 * 1024)
        "ID3\u0003".toByteArray(Charsets.US_ASCII).copyInto(mp3, 0)
        val counting = CountingInputStream(ByteArrayInputStream(mp3))
        var metaCalled = false
        val ok = FileStreamer.streamWavInputStream(
            input = counting,
            displayName = "song.mp3",
            fastBatch = true,
            onMeta = { metaCalled = true },
            onChunk = {}
        )
        assertFalse(ok)
        assertFalse(metaCalled)
        assertEquals(4, counting.bytesRead)
    }
}

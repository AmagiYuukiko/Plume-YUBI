package com.yg.frenchasr.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    private class CountingInputStream(private val delegate: InputStream, private val oneByteAtATime: Boolean = false) : InputStream() {
        var bytesRead = 0
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val maxRead = if (oneByteAtATime) minOf(1, len) else len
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
        val slowStream = CountingInputStream(ByteArrayInputStream(wavBytes), oneByteAtATime = true)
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

        assertEquals(100L, FileStreamer.chunkIntervalMs(1.0))
        assertEquals(50L, FileStreamer.chunkIntervalMs(2.0))
        assertEquals(25L, FileStreamer.chunkIntervalMs(4.0))
        assertEquals(400L, FileStreamer.chunkIntervalMs(0.0)) // 极小速度被安全钳位，不除零
    }
}

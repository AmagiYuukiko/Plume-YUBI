package com.yg.frenchasr.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * 本地音频文件解码 + 1x 流式推送。
 * - WAV(PCM16/8) 直接读，不依赖解码器
 * - mp3/m4a/ogg 走 MediaExtractor + MediaCodec 解成 PCM
 * - 统一重采样到 16 kHz 单声道
 */
class FileStreamer(private val ctx: Context) {

    data class Decoded(
        val displayName: String,
        val sourceRate: Int,
        val sourceChannels: Int,
        val samples16k: ShortArray,
        val durationSec: Double
    )

    @Volatile private var streaming = false
    private var streamThread: Thread? = null
    private var player: MediaPlayer? = null

    val isStreaming: Boolean get() = streaming

    // ---------------- 解码 ----------------

    fun decode(uri: Uri): Decoded {
        val name = queryName(uri) ?: File(uri.path ?: "audio").name
        val wav = tryDecodeWav(uri)
        if (wav != null) {
            val mono = Dsp.downmixToMono(wav.samples, wav.channels)
            val pcm16k = Dsp.floatToPcm16(Dsp.resample(mono, wav.rate, 16000))
            return Decoded(name, wav.rate, wav.channels, pcm16k, pcm16k.size / 16000.0)
        }
        val pcm = decodeWithMediaCodec(uri)
        val pcm16k = Dsp.floatToPcm16(Dsp.resample(pcm.samples, pcm.rate, 16000))
        return Decoded(name, pcm.rate, pcm.channels, pcm16k, pcm16k.size / 16000.0)
    }

    fun decodeAsset(assetPath: String): Decoded {
        val name = assetPath.substringAfterLast('/')
        val bytes = ctx.assets.open(assetPath).use { it.readBytes() }
        val wav = tryParseWav(bytes)
        if (wav != null) {
            val mono = Dsp.downmixToMono(wav.samples, wav.channels)
            val pcm16k = Dsp.floatToPcm16(Dsp.resample(mono, wav.rate, 16000))
            return Decoded(name, wav.rate, wav.channels, pcm16k, pcm16k.size / 16000.0)
        }
        throw IllegalStateException("内置音频不是可解析的 WAV：$assetPath")
    }

    data class RawWav(val rate: Int, val channels: Int, val samples: FloatArray)

    private fun tryDecodeWav(uri: Uri): RawWav? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input -> tryParseWav(readAll(input)) }
    }.getOrNull()

    /** 解析 RIFF/WAVE，仅支持 PCM 8/16/24/32bit 与 float32 */
    fun tryParseWav(bytes: ByteArray): RawWav? {
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() || bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var fmt: MediaFormatData? = null
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            val body = pos + 8
            if (size < 0 || body + size > bytes.size) break
            when (id) {
                "fmt " -> {
                    val audioFormat = bb.getShort(body).toInt() and 0xFFFF
                    val channels = bb.getShort(body + 2).toInt() and 0xFFFF
                    val rate = bb.getInt(body + 4)
                    val bits = bb.getShort(body + 14).toInt() and 0xFFFF
                    fmt = MediaFormatData(audioFormat, channels, rate, bits)
                }
                "data" -> {
                    val f = fmt ?: return null
                    val samples = pcmToFloat(bytes, body, size, f)
                    return RawWav(f.rate, f.channels, samples)
                }
            }
            pos = body + size + (size and 1)
        }
        return null
    }

    private data class MediaFormatData(val format: Int, val channels: Int, val rate: Int, val bits: Int)

    private fun pcmToFloat(bytes: ByteArray, offset: Int, size: Int, f: MediaFormatData): FloatArray {
        val bb = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.LITTLE_ENDIAN)
        return when {
            f.format == 3 && f.bits == 32 -> FloatArray(size / 4) { bb.getFloat(it * 4) }
            f.bits == 16 -> ShortArray(size / 2) { bb.getShort(it * 2) }.let { Dsp.pcm16ToFloat(it) }
            f.bits == 8 -> FloatArray(size) { ((bytes[offset + it].toInt() and 0xFF) - 128) / 128f }
            f.bits == 24 -> FloatArray(size / 3) { i ->
                val b0 = bytes[offset + i * 3].toInt() and 0xFF
                val b1 = bytes[offset + i * 3 + 1].toInt() and 0xFF
                val b2 = bytes[offset + i * 3 + 2].toInt()
                ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            f.bits == 32 -> IntArray(size / 4) { bb.getInt(it * 4) }.let { a -> FloatArray(a.size) { a[it] / 2147483648f } }
            else -> FloatArray(0)
        }
    }

    private data class RawPcm(val rate: Int, val channels: Int, val samples: FloatArray)

    private fun decodeWithMediaCodec(uri: Uri): RawPcm {
        val extractor = MediaExtractor()
        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
        } ?: extractor.setDataSource(uri.toString())
        var track = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                track = i; format = f; break
            }
        }
        require(track >= 0) { "文件中没有音频轨道" }
        extractor.selectTrack(track)
        val fmt = format!!
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()

        val outRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        val outChannels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        val chunks = ArrayList<FloatArray>()
        val info = MediaCodec.BufferInfo()
        var sawInputEnd = false
        var sawOutputEnd = false
        var pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2

        while (!sawOutputEnd) {
            if (!sawInputEnd) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    val n = extractor.readSampleData(buf, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEnd = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            when {
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val copy = ByteBuffer.allocate(info.size).order(ByteOrder.LITTLE_ENDIAN)
                    copy.put(buf)
                    copy.flip()
                    if (pcmEncoding == 4) { // ENCODING_PCM_FLOAT
                        val fa = FloatArray(info.size / 4)
                        copy.asFloatBuffer().get(fa)
                        chunks.add(fa)
                    } else {
                        val sa = ShortArray(info.size / 2)
                        copy.asShortBuffer().get(sa)
                        chunks.add(Dsp.pcm16ToFloat(sa))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEnd = true
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val nf = codec.outputFormat
                    if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = nf.getInteger(MediaFormat.KEY_PCM_ENCODING)
                }
            }
        }
        codec.stop(); codec.release(); extractor.release()
        val total = chunks.sumOf { it.size }
        val merged = FloatArray(total)
        var off = 0
        for (c in chunks) { System.arraycopy(c, 0, merged, off, c.size); off += c.size }
        return RawPcm(outRate, outChannels, merged)
    }

    private fun readAll(input: InputStream): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            bos.write(buf, 0, n)
        }
        return bos.toByteArray()
    }

    // ---------------- 1x 流式推送 ----------------

    /**
     * 按 100 ms 一片推给 pipeline。speed=1.0 为真实 1x，speed>1 为高速基准。
     */
    fun startStreaming(
        decoded: Decoded,
        speed: Double,
        playAudio: Boolean,
        onChunk: (ShortArray) -> Unit,
        onProgress: (Double) -> Unit,
        onDone: () -> Unit
    ) {
        stopStreaming()
        streaming = true
        if (playAudio) {
            runCatching {
                val p = MediaPlayer()
                p.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                p.setOnPreparedListener { it.start() }
                p.setOnCompletionListener { it.release() }
                player = p
            }
        }
        val chunk = 1600
        val total = decoded.samples16k.size
        streamThread = Thread({
            var pos = 0
            val perChunkMs = (100.0 / speed).toLong()
            var nextAt = System.currentTimeMillis()
            while (streaming && pos < total) {
                val n = min(chunk, total - pos)
                onChunk(decoded.samples16k.copyOfRange(pos, pos + n))
                pos += n
                onProgress(pos.toDouble() / total)
                nextAt += perChunkMs
                val sleep = nextAt - System.currentTimeMillis()
                if (sleep > 0) runCatching { Thread.sleep(sleep) }
            }
            streaming = false
            onDone()
        }, "file-stream").apply { isDaemon = true; start() }
    }

    fun stopStreaming() {
        streaming = false
        runCatching { streamThread?.join(300) }
        streamThread = null
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
    }

    private fun queryName(uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
}

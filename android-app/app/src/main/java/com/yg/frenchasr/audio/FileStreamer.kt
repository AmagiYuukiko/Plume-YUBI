package com.yg.frenchasr.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * 本地音频文件解码 + 1x 流式推送（支持 AudioTrack 同步播放）。
 * - WAV(PCM16/8/24/32/float32) 直接读，不依赖解码器
 * - mp3/m4a/ogg 走 MediaExtractor + MediaCodec 解成 PCM
 * - 统一混音至单声道并重采样到 16 kHz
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
    @Volatile private var audioTrack: AudioTrack? = null

    val isStreaming: Boolean get() = streaming

    // ---------------- 解码 ----------------

    fun decode(uri: Uri): Decoded {
        val name = queryName(uri) ?: File(uri.path ?: "audio").name
        val wav = tryDecodeWav(uri)
        if (wav != null) {
            return toDecoded16k(name, wav.rate, wav.channels, wav.samples)
        }
        val pcm = decodeWithMediaCodec(uri)
        return toDecoded16k(name, pcm.rate, pcm.channels, pcm.samples)
    }

    fun decodeAsset(assetPath: String): Decoded {
        val name = assetPath.substringAfterLast('/')
        val wav = ctx.assets.open(assetPath).use { tryReadWav(it) }
            ?: throw IllegalStateException("内置音频不是可解析的 WAV：$assetPath")
        return toDecoded16k(name, wav.rate, wav.channels, wav.samples)
    }

    data class RawWav(val rate: Int, val channels: Int, val samples: FloatArray)

    private fun tryDecodeWav(uri: Uri): RawWav? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input -> tryReadWav(input) }
    }.getOrNull()

    /** 解析 RIFF/WAVE，仅支持 PCM 8/16/24/32bit 与 float32 */
    fun tryParseWav(bytes: ByteArray): RawWav? = Companion.tryParseWav(bytes)

    private data class RawPcm(val rate: Int, val channels: Int, val samples: FloatArray)

    private fun decodeWithMediaCodec(uri: Uri): RawPcm {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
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
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()

            var outRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var outChannels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val chunks = ArrayList<FloatArray>()
            val info = MediaCodec.BufferInfo()
            var sawInputEnd = false
            var sawOutputEnd = false
            var pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2

            while (!sawOutputEnd) {
                if (!sawInputEnd) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = dec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEnd = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val buf = dec.getOutputBuffer(outIdx)!!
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
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEnd = true
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = dec.outputFormat
                        if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = nf.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outChannels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
            }
            val total = chunks.sumOf { it.size }
            val merged = FloatArray(total)
            var off = 0
            for (c in chunks) { System.arraycopy(c, 0, merged, off, c.size); off += c.size }
            return RawPcm(outRate, outChannels, merged)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    // ---------------- 1x 流式推送 ----------------

    /**
     * 按 100 ms 一片推给 pipeline。speed=1.0 为真实 1x（支持 AudioTrack 同步播放），speed>1 为高速基准。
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
        val track = if (shouldPlayTrack(playAudio, speed)) createAudioTrack(TARGET_RATE) else null
        audioTrack = track
        val total = decoded.samples16k.size
        val perChunkMs = chunkIntervalMs(speed)
        streamThread = Thread({
            var pos = 0
            var nextAt = System.currentTimeMillis()
            while (streaming && pos < total) {
                val n = min(CHUNK_SAMPLES, total - pos)
                val pcmChunk = decoded.samples16k.copyOfRange(pos, pos + n)
                onChunk(pcmChunk)
                if (streaming && track != null) {
                    runCatching { track.write(pcmChunk, 0, n, AudioTrack.WRITE_BLOCKING) }
                }
                pos += n
                onProgress(pos.toDouble() / total)
                nextAt += perChunkMs
                val sleep = nextAt - System.currentTimeMillis()
                if (sleep > 0 && streaming) {
                    try {
                        Thread.sleep(sleep)
                    } catch (_: InterruptedException) {
                        if (!streaming) break
                    }
                }
            }
            val naturalEnd = streaming
            streaming = false
            if (naturalEnd && track != null) {
                runCatching { track.stop() }
            }
            onDone()
        }, "file-stream").apply { isDaemon = true; start() }
    }

    fun stopStreaming() {
        streaming = false
        val track = audioTrack
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
        }
        val th = streamThread
        th?.interrupt()
        if (th != null && th !== Thread.currentThread()) {
            runCatching { th.join(500) }
        }
        streamThread = null
        audioTrack = null
        track?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
    }

    private fun createAudioTrack(sampleRate: Int): AudioTrack? = runCatching {
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = maxOf(if (minBytes > 0) minBytes else 0, CHUNK_SAMPLES * 2 * 4)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        track.play()
        track
    }.getOrNull()

    private fun queryName(uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()

    companion object {
        const val TARGET_RATE = 16000
        const val CHUNK_SAMPLES = 1600

        private data class MediaFormatData(val format: Int, val channels: Int, val rate: Int, val bits: Int)

        internal fun toDecoded16k(name: String, rate: Int, channels: Int, samples: FloatArray): Decoded {
            val mono = Dsp.downmixToMono(samples, channels)
            val pcm16k = Dsp.floatToPcm16(Dsp.resample(mono, rate, TARGET_RATE))
            return Decoded(name, rate, channels, pcm16k, pcm16k.size / TARGET_RATE.toDouble())
        }

        internal fun isRiffHeader(header: ByteArray, offset: Int = 0): Boolean =
            header.size >= offset + 4 &&
                header[offset] == 'R'.code.toByte() &&
                header[offset + 1] == 'I'.code.toByte() &&
                header[offset + 2] == 'F'.code.toByte() &&
                header[offset + 3] == 'F'.code.toByte()

        internal fun isWaveHeader(header: ByteArray, offset: Int = 8): Boolean =
            header.size >= offset + 4 &&
                header[offset] == 'W'.code.toByte() &&
                header[offset + 1] == 'A'.code.toByte() &&
                header[offset + 2] == 'V'.code.toByte() &&
                header[offset + 3] == 'E'.code.toByte()

        private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Boolean {
            var read = 0
            while (read < len) {
                val n = input.read(buf, off + read, len - read)
                if (n < 0) return false
                read += n
            }
            return true
        }

        /**
         * 先只读前 4 字节判断是否为 `RIFF`：非 WAV（如 MP3/M4A/OGG）立即返回 null，
         * 避免大文件全量读入内存后再被拒。
         */
        internal fun tryReadWav(input: InputStream): RawWav? {
            val magic = ByteArray(4)
            if (!readFully(input, magic, 0, 4)) return null
            if (!isRiffHeader(magic)) return null
            val restHeader = ByteArray(8)
            if (!readFully(input, restHeader, 0, 8)) return null
            if (!isWaveHeader(restHeader, offset = 4)) return null
            val bos = ByteArrayOutputStream()
            bos.write(magic)
            bos.write(restHeader)
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) bos.write(buf, 0, n)
            }
            return tryParseWav(bos.toByteArray())
        }

        /** 解析 RIFF/WAVE，仅支持 PCM 8/16/24/32bit 与 float32 */
        fun tryParseWav(bytes: ByteArray): RawWav? {
            if (bytes.size < 44) return null
            if (!isRiffHeader(bytes) || !isWaveHeader(bytes)) return null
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
                        if (size < 16) return null
                        val audioFormat = bb.getShort(body).toInt() and 0xFFFF
                        val channels = bb.getShort(body + 2).toInt() and 0xFFFF
                        val rate = bb.getInt(body + 4)
                        val bits = bb.getShort(body + 14).toInt() and 0xFFFF
                        if (channels <= 0 || rate <= 0) return null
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

        /** 仅在 1x 实时播放时启用 AudioTrack 同步放音，2x/4x 基准模式避免被音频缓冲阻塞降速。 */
        internal fun shouldPlayTrack(playAudio: Boolean, speed: Double): Boolean =
            playAudio && speed <= 1.05

        internal fun chunkIntervalMs(speed: Double): Long =
            (100.0 / speed.coerceIn(0.25, 16.0)).toLong().coerceAtLeast(1L)
    }
}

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
 * 本地音频文件解码 + 1x / 极速流式推送（支持 AudioTrack 同步播放与低内存流式解码）。
 * - WAV(PCM16/8/24/32/float32) 直接按小块流式读取并重采样，峰值堆 < 2 MB
 * - mp3/m4a/ogg 走 MediaExtractor + MediaCodec 边解边下混重采样推送，不攒整文件缓冲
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

    data class StreamMeta(
        val displayName: String,
        val sourceRate: Int,
        val sourceChannels: Int,
        val durationSec: Double
    )

    @Volatile private var streaming = false
    private var streamThread: Thread? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private val trackLock = Any()

    val isStreaming: Boolean get() = streaming

    // ---------------- 解码（向后兼容旧接口） ----------------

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

    private fun openAudioCodec(uri: Uri): Triple<MediaExtractor, MediaCodec, MediaFormat> {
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
            return Triple(extractor, dec, fmt)
        } catch (t: Throwable) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            throw t
        }
    }

    private fun decodeWithMediaCodec(uri: Uri): RawPcm {
        val opened = openAudioCodec(uri)
        val extractor = opened.first
        val dec = opened.second
        val fmt = opened.third
        try {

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
            runCatching { dec.stop() }
            runCatching { dec.release() }
            runCatching { extractor.release() }
        }
    }

    // ---------------- 低内存真流式解码 + 推送 ----------------

    /**
     * 低内存流式解码并推送任意 URI 音频文件。
     * WAV 走固定小块（~16 KB）流式读 + 重采样；非 WAV 走 MediaCodec 边解边推，不在堆上攒整文件。
     * 当 [fastBatch] 为 true 或 [speed] <= 0.0 时跳过 AudioTrack 与 sleep，以最大吞吐批处理。
     */
    fun startStreamingUri(
        uri: Uri,
        speed: Double,
        playAudio: Boolean,
        fastBatch: Boolean = false,
        onMeta: (StreamMeta) -> Unit = {},
        onChunk: (ShortArray) -> Unit,
        onProgress: (Double) -> Unit,
        onDone: (error: Throwable?) -> Unit
    ) {
        stopStreaming()
        streaming = true
        val isFastBatch = isFastBatchMode(fastBatch, speed)
        val track = if (!isFastBatch && shouldPlayTrack(playAudio, speed)) createAudioTrack(TARGET_RATE) else null
        synchronized(trackLock) { audioTrack = track }
        streamThread = Thread({
            var error: Throwable? = null
            try {
                val name = queryName(uri) ?: File(uri.path ?: "audio").name
                var handledAsWav = false
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    handledAsWav = streamWavInputStream(
                        input = input,
                        displayName = name,
                        speed = speed,
                        playAudio = playAudio,
                        fastBatch = isFastBatch,
                        isRunning = { streaming },
                        audioTrack = track,
                        onMeta = onMeta,
                        onChunk = onChunk,
                        onProgress = onProgress
                    )
                }
                if (!handledAsWav && streaming) {
                    streamWithMediaCodec(
                        uri = uri,
                        displayName = name,
                        speed = speed,
                        fastBatch = isFastBatch,
                        audioTrack = track,
                        onMeta = onMeta,
                        onChunk = onChunk,
                        onProgress = onProgress
                    )
                }
            } catch (t: Throwable) {
                if (streaming) error = t
            } finally {
                finishStreaming(track, error, onDone)
            }
        }, "file-stream-uri").apply { isDaemon = true; start() }
    }

    /**
     * 低内存流式解码并推送 APK 内置 WAV 资源。
     */
    fun startStreamingAsset(
        assetPath: String,
        speed: Double,
        playAudio: Boolean,
        fastBatch: Boolean = false,
        onMeta: (StreamMeta) -> Unit = {},
        onChunk: (ShortArray) -> Unit,
        onProgress: (Double) -> Unit,
        onDone: (error: Throwable?) -> Unit
    ) {
        stopStreaming()
        streaming = true
        val isFastBatch = isFastBatchMode(fastBatch, speed)
        val track = if (!isFastBatch && shouldPlayTrack(playAudio, speed)) createAudioTrack(TARGET_RATE) else null
        synchronized(trackLock) { audioTrack = track }
        streamThread = Thread({
            var error: Throwable? = null
            try {
                val name = assetPath.substringAfterLast('/')
                val handled = ctx.assets.open(assetPath).use { input ->
                    streamWavInputStream(
                        input = input,
                        displayName = name,
                        speed = speed,
                        playAudio = playAudio,
                        fastBatch = isFastBatch,
                        isRunning = { streaming },
                        audioTrack = track,
                        onMeta = onMeta,
                        onChunk = onChunk,
                        onProgress = onProgress
                    )
                }
                if (!handled && streaming) {
                    throw IllegalStateException("内置音频不是可解析的 WAV：$assetPath")
                }
            } catch (t: Throwable) {
                if (streaming) error = t
            } finally {
                finishStreaming(track, error, onDone)
            }
        }, "file-stream-asset").apply { isDaemon = true; start() }
    }

    private fun finishStreaming(track: AudioTrack?, error: Throwable?, onDone: (Throwable?) -> Unit) {
        val naturalEnd = streaming
        streaming = false
        val toRelease = synchronized(trackLock) {
            if (audioTrack === track) {
                audioTrack = null
                track
            } else {
                null
            }
        }
        toRelease?.let {
            if (naturalEnd) runCatching { it.stop() }
            runCatching { it.release() }
        }
        runCatching { onDone(error) }
    }

    private fun streamWithMediaCodec(
        uri: Uri,
        displayName: String,
        speed: Double,
        fastBatch: Boolean,
        audioTrack: AudioTrack?,
        onMeta: (StreamMeta) -> Unit,
        onChunk: (ShortArray) -> Unit,
        onProgress: (Double) -> Unit
    ) {
        val opened = openAudioCodec(uri)
        val extractor = opened.first
        val dec = opened.second
        val fmt = opened.third
        try {

            var outRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var outChannels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else -1L
            val durationSec = if (durationUs > 0L) durationUs / 1_000_000.0 else 0.0

            var resampler = StreamingResampler(outRate.coerceAtLeast(1), TARGET_RATE)
            val emitter = ChunkEmitter(
                fastBatch = fastBatch,
                speed = speed,
                audioTrack = audioTrack,
                isRunning = { streaming },
                sleepFn = { ms -> Thread.sleep(ms) },
                onChunk = onChunk
            )
            var metaSent = false
            var scratch = ByteArray(WAV_READ_CHUNK_BYTES)
            val info = MediaCodec.BufferInfo()
            var sawInputEnd = false
            var sawOutputEnd = false

            while (!sawOutputEnd && streaming) {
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
                        if (info.size > 0 && streaming) {
                            if (!metaSent) {
                                metaSent = true
                                onMeta(StreamMeta(displayName, outRate, outChannels, durationSec))
                            }
                            val buf = dec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            if (scratch.size < info.size) {
                                scratch = ByteArray(info.size)
                            }
                            buf.get(scratch, 0, info.size)
                            val floats = decodeCodecFrameToFloat(scratch, info.size, pcmEncoding)
                            if (floats.isNotEmpty()) {
                                val mono = Dsp.downmixToMono(floats, outChannels.coerceAtLeast(1))
                                val resampled = resampler.process(mono)
                                emitter.push(resampled)
                            }
                            if (durationUs > 0L && info.presentationTimeUs >= 0L && streaming) {
                                onProgress((info.presentationTimeUs.toDouble() / durationUs).coerceIn(0.0, 1.0))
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
                        if (outRate > 0 && outRate != resampler.fromRate) {
                            resampler = StreamingResampler(outRate, TARGET_RATE)
                        }
                    }
                }
            }
            if (streaming) {
                if (!metaSent) {
                    onMeta(StreamMeta(displayName, outRate, outChannels, durationSec))
                }
                emitter.flushTail()
                onProgress(1.0)
            }
        } finally {
            runCatching { dec.stop() }
            runCatching { dec.release() }
            runCatching { extractor.release() }
        }
    }

    // ---------------- 1x 流式推送（向后兼容旧接口） ----------------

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
        synchronized(trackLock) { audioTrack = track }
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
            val toRelease = synchronized(trackLock) {
                if (audioTrack === track) {
                    audioTrack = null
                    track
                } else {
                    null
                }
            }
            toRelease?.let {
                if (naturalEnd) runCatching { it.stop() }
                runCatching { it.release() }
            }
            onDone()
        }, "file-stream").apply { isDaemon = true; start() }
    }

    fun stopStreaming() {
        streaming = false
        val track = synchronized(trackLock) { audioTrack }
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
        val toRelease = synchronized(trackLock) {
            val t = audioTrack
            audioTrack = null
            t
        }
        toRelease?.let {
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
        internal const val WAV_READ_CHUNK_BYTES = 16 * 1024

        private data class MediaFormatData(val format: Int, val channels: Int, val rate: Int, val bits: Int)
        private data class WavDataHeader(val fmt: MediaFormatData, val dataBytes: Long)

        internal class ChunkEmitter(
            private val fastBatch: Boolean,
            private val speed: Double,
            private val audioTrack: AudioTrack?,
            private val isRunning: () -> Boolean,
            private val sleepFn: (Long) -> Unit,
            private val onChunk: (ShortArray) -> Unit
        ) {
            private val buf = ShortArray(CHUNK_SAMPLES)
            private var fill = 0
            private val perChunkMs = if (fastBatch) 0L else chunkIntervalMs(speed)
            private var clockStarted = false
            private var nextAt = 0L

            fun push(resampledMono: FloatArray) {
                for (sample in resampledMono) {
                    if (!isRunning()) return
                    val v = (sample * 32767.0f).coerceIn(-32768f, 32767f).toInt().toShort()
                    buf[fill++] = v
                    if (fill == CHUNK_SAMPLES) {
                        emit(buf.copyOf())
                        fill = 0
                    }
                }
            }

            fun flushTail() {
                if (fill > 0 && isRunning()) {
                    emit(buf.copyOf(fill))
                    fill = 0
                }
            }

            private fun emit(chunk: ShortArray) {
                if (!isRunning()) return
                if (!clockStarted) {
                    nextAt = System.currentTimeMillis()
                    clockStarted = true
                }
                onChunk(chunk)
                if (!isRunning()) return
                val track = audioTrack
                if (!fastBatch && track != null) {
                    runCatching { track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING) }
                }
                if (!fastBatch && perChunkMs > 0L && isRunning()) {
                    nextAt += perChunkMs
                    val sleep = nextAt - System.currentTimeMillis()
                    if (sleep > 0L && isRunning()) {
                        try {
                            sleepFn(sleep)
                        } catch (_: InterruptedException) {
                            // 外层循环检查 isRunning() 立即退出
                        }
                    }
                }
            }
        }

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

        private fun skipFully(input: InputStream, bytesToSkip: Long): Boolean {
            var rem = bytesToSkip
            var scratch: ByteArray? = null
            while (rem > 0L) {
                val skipped = input.skip(rem)
                if (skipped > 0L) {
                    rem -= skipped
                } else {
                    val buf = scratch ?: ByteArray(minOf(rem, 4096L).toInt()).also { scratch = it }
                    val toRead = minOf(rem, buf.size.toLong()).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n < 0) return false
                    rem -= n
                }
            }
            return true
        }

        private fun parseWavHeader(input: InputStream): WavDataHeader? {
            val magic = ByteArray(4)
            if (!readFully(input, magic, 0, 4)) return null
            if (!isRiffHeader(magic)) return null
            val restHeader = ByteArray(8)
            if (!readFully(input, restHeader, 0, 8)) return null
            if (!isWaveHeader(restHeader, offset = 4)) return null

            val chunkHdr = ByteArray(8)
            val hdrBb = ByteBuffer.wrap(chunkHdr).order(ByteOrder.LITTLE_ENDIAN)
            var fmt: MediaFormatData? = null
            while (readFully(input, chunkHdr, 0, 8)) {
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val rawSize = hdrBb.getInt(4)
                val unsignedSize = rawSize.toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        if (unsignedSize < 16L) return null
                        val readLen = minOf(unsignedSize, 64L).toInt()
                        val fmtBuf = ByteArray(readLen)
                        if (!readFully(input, fmtBuf, 0, readLen)) return null
                        if (unsignedSize > readLen && !skipFully(input, unsignedSize - readLen)) return null
                        if ((unsignedSize and 1L) != 0L && !skipFully(input, 1L)) return null

                        val bb = ByteBuffer.wrap(fmtBuf).order(ByteOrder.LITTLE_ENDIAN)
                        val audioFormat = bb.getShort(0).toInt() and 0xFFFF
                        val channels = bb.getShort(2).toInt() and 0xFFFF
                        val rate = bb.getInt(4)
                        val bits = bb.getShort(14).toInt() and 0xFFFF
                        if (channels <= 0 || rate <= 0) return null

                        val effFormat = if (audioFormat == 0xFFFE && readLen >= 40) bb.getInt(24) else audioFormat
                        val validPcm = effFormat == 1 && (bits == 8 || bits == 16 || bits == 24 || bits == 32)
                        val validFloat = effFormat == 3 && bits == 32
                        if (!validPcm && !validFloat) return null
                        fmt = MediaFormatData(effFormat, channels, rate, bits)
                    }
                    "data" -> {
                        val f = fmt ?: return null
                        return WavDataHeader(f, unsignedSize)
                    }
                    else -> {
                        val skipLen = unsignedSize + (unsignedSize and 1L)
                        if (!skipFully(input, skipLen)) return null
                    }
                }
            }
            return null
        }

        /**
         * 纯 JVM 可测的流式 WAV 解码核心：只读头 + 固定 ~16 KB 小块读取、下混、连续相位重采样并切片推给 [onChunk]。
         * 非 WAV 流或不支持的头在未触发 [onMeta] 前返回 false。
         */
        internal fun streamWavInputStream(
            input: InputStream,
            displayName: String,
            speed: Double = 1.0,
            playAudio: Boolean = false,
            fastBatch: Boolean = false,
            isRunning: () -> Boolean = { true },
            audioTrack: AudioTrack? = null,
            sleepFn: (Long) -> Unit = { ms -> Thread.sleep(ms) },
            onMeta: (StreamMeta) -> Unit = {},
            onChunk: (ShortArray) -> Unit,
            onProgress: (Double) -> Unit = {}
        ): Boolean {
            val header = parseWavHeader(input) ?: return false
            val f = header.fmt
            val bytesPerSample = f.bits / 8
            val frameBytes = f.channels * bytesPerSample
            if (frameBytes <= 0) return false

            val knownSize = header.dataBytes < 0xFFFFFFFFL
            val durationSec = if (knownSize) (header.dataBytes / frameBytes).toDouble() / f.rate.toDouble() else 0.0
            onMeta(StreamMeta(displayName, f.rate, f.channels, durationSec))

            val isFast = isFastBatchMode(fastBatch, speed)
            val emitter = ChunkEmitter(
                fastBatch = isFast,
                speed = speed,
                audioTrack = if (!isFast && playAudio) audioTrack else null,
                isRunning = isRunning,
                sleepFn = sleepFn,
                onChunk = onChunk
            )
            val resampler = StreamingResampler(f.rate, TARGET_RATE)
            val framesPerBuf = (WAV_READ_CHUNK_BYTES / frameBytes).coerceAtLeast(1)
            val readBuf = ByteArray(framesPerBuf * frameBytes)

            var remaining = if (knownSize) header.dataBytes else Long.MAX_VALUE
            var totalRead = 0L
            var carry = 0

            while (isRunning() && remaining > 0L) {
                val maxRead = minOf((readBuf.size - carry).toLong(), remaining).toInt()
                val n = input.read(readBuf, carry, maxRead)
                if (n < 0) break
                if (n == 0) continue
                remaining -= n
                totalRead += n

                val available = carry + n
                val completeFrames = available / frameBytes
                val usedBytes = completeFrames * frameBytes
                if (completeFrames > 0) {
                    val interleaved = pcmToFloat(readBuf, 0, usedBytes, f)
                    val mono = Dsp.downmixToMono(interleaved, f.channels)
                    val resampled = resampler.process(mono)
                    emitter.push(resampled)
                }
                val leftover = available - usedBytes
                if (leftover > 0) {
                    System.arraycopy(readBuf, usedBytes, readBuf, 0, leftover)
                }
                carry = leftover
                if (knownSize && header.dataBytes > 0L && isRunning()) {
                    onProgress((totalRead.toDouble() / header.dataBytes.toDouble()).coerceIn(0.0, 1.0))
                }
            }

            if (isRunning()) {
                emitter.flushTail()
                onProgress(1.0)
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

        private fun decodeCodecFrameToFloat(bytes: ByteArray, size: Int, pcmEncoding: Int): FloatArray {
            val f = when (pcmEncoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> MediaFormatData(3, 1, TARGET_RATE, 32)
                AudioFormat.ENCODING_PCM_8BIT -> MediaFormatData(1, 1, TARGET_RATE, 8)
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> MediaFormatData(1, 1, TARGET_RATE, 24)
                AudioFormat.ENCODING_PCM_32BIT -> MediaFormatData(1, 1, TARGET_RATE, 32)
                else -> MediaFormatData(1, 1, TARGET_RATE, 16)
            }
            return pcmToFloat(bytes, 0, size, f)
        }

        private fun pcmToFloat(bytes: ByteArray, offset: Int, size: Int, f: MediaFormatData): FloatArray {
            val bb = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.LITTLE_ENDIAN)
            return when {
                f.format == 3 && f.bits == 32 -> FloatArray(size / 4) { bb.getFloat(it * 4) }
                f.bits == 16 -> FloatArray(size / 2) { bb.getShort(it * 2) / 32768.0f }
                f.bits == 8 -> FloatArray(size) { ((bytes[offset + it].toInt() and 0xFF) - 128) / 128f }
                f.bits == 24 -> FloatArray(size / 3) { i ->
                    val b0 = bytes[offset + i * 3].toInt() and 0xFF
                    val b1 = bytes[offset + i * 3 + 1].toInt() and 0xFF
                    val b2 = bytes[offset + i * 3 + 2].toInt()
                    ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                }
                f.bits == 32 -> FloatArray(size / 4) { bb.getInt(it * 4) / 2147483648f }
                else -> FloatArray(0)
            }
        }

        /** 极速批处理模式判定：显式开启 fastBatch 或 speed <= 0.0 */
        internal fun isFastBatchMode(fastBatch: Boolean, speed: Double): Boolean =
            fastBatch || speed <= 0.0

        /** 仅在 1x 实时播放时启用 AudioTrack 同步放音，2x/4x 基准模式避免被音频缓冲阻塞降速。 */
        internal fun shouldPlayTrack(playAudio: Boolean, speed: Double): Boolean =
            playAudio && speed > 0.0 && speed <= 1.05

        internal fun chunkIntervalMs(speed: Double): Long =
            (100.0 / speed.coerceIn(0.25, 16.0)).toLong().coerceAtLeast(1L)
    }
}

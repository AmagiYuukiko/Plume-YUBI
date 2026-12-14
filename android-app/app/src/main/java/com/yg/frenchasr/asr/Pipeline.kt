package com.yg.frenchasr.asr

import com.k2fsa.sherpa.onnx.Vad
import com.yg.frenchasr.audio.Dsp
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelKind
import com.yg.frenchasr.core.SpeakerSide
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class VadSegment(val start: Long, val samples: FloatArray)

internal interface VadAdapter {
    fun acceptWaveform(samples: FloatArray)
    fun isSpeechDetected(): Boolean
    fun empty(): Boolean
    fun front(): VadSegment?
    fun pop()
    fun flush()
    fun reset()
}

private class SherpaVadAdapter(private val vad: Vad) : VadAdapter {
    override fun acceptWaveform(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun isSpeechDetected(): Boolean = vad.isSpeechDetected()
    override fun empty(): Boolean = vad.empty()
    override fun front(): VadSegment? {
        val seg = vad.front()
        // 必须先拷贝再允许上层 pop() 释放底层缓冲（见 PITFALLS #3）
        return VadSegment(seg.start, seg.samples?.copyOf() ?: FloatArray(0))
    }
    override fun pop() = vad.pop()
    override fun flush() = vad.flush()
    override fun reset() = vad.reset()
}

internal interface OnlineStreamHandle {
    fun step(samples: FloatArray): OnlineStepResult
    fun flush(): OnlineStepResult
    fun reset()
    fun release()
}

internal interface OnlineAdapter {
    fun open(): OnlineStreamHandle?
}

private class SherpaOnlineAdapter(private val engine: SherpaEngine) : OnlineAdapter {
    override fun open(): OnlineStreamHandle? {
        val stream = engine.createOnlineStream() ?: return null
        return object : OnlineStreamHandle {
            override fun step(samples: FloatArray): OnlineStepResult = engine.stepOnline(stream, samples)
            override fun flush(): OnlineStepResult = engine.flushOnline(stream)
            override fun reset() = engine.resetOnline(stream)
            override fun release() {
                runCatching { stream.release() }
            }
        }
    }
}

/**
 * 双轨准实时管线：
 *  - 离线模型：Silero VAD 切段 + 定时草稿预览 + 定稿推理；
 *  - 流式模型：音频切片直通单线程 worker 步进 OnlineStream，文本变化立即刷草稿，命中端点或 flush 定稿。
 * 推理全部丢到单线程 worker 串行执行，绝不阻塞采集线程。
 */
class Pipeline internal constructor(
    private val vadAdapter: VadAdapter,
    private val settings: AsrSettings,
    private val listener: Listener,
    private val onlineAdapter: OnlineAdapter?,
    private val transcribeFn: (FloatArray, String?) -> TranscribeResult
) {
    internal constructor(
        vadAdapter: VadAdapter,
        settings: AsrSettings,
        listener: Listener,
        transcribeFn: (FloatArray, String?) -> TranscribeResult
    ) : this(vadAdapter, settings, listener, null, transcribeFn)

    constructor(
        engine: SherpaEngine,
        vad: Vad,
        settings: AsrSettings,
        listener: Listener
    ) : this(
        vadAdapter = SherpaVadAdapter(vad),
        settings = settings,
        listener = listener,
        onlineAdapter = if (engine.isStreaming) SherpaOnlineAdapter(engine) else null,
        transcribeFn = { samples, lang -> engine.transcribeDetailed(samples, lang) }
    )

    /** 联网云端识别模式：复用本地 Silero VAD 切句，整句交由云端回调转写（不启动 500ms 轮询预览）。 */
    constructor(
        vad: Vad,
        settings: AsrSettings,
        listener: Listener,
        transcribeFn: (FloatArray, String?) -> TranscribeResult
    ) : this(
        vadAdapter = SherpaVadAdapter(vad),
        settings = settings,
        listener = listener,
        onlineAdapter = null,
        transcribeFn = transcribeFn
    )

    interface Listener {
        fun onDraft(text: String, ms: Long, audioSec: Double)
        fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long)
        fun onFinalDetailed(text: String, startSec: Double, endSec: Double, ms: Long, detectedLang: String) =
            onFinal(text, startSec, endSec, ms)

        /**
         * 带「这句音频提交时属于哪个说话人」的定稿回调。
         * 默认回落到 5 参版本，保证旧实现（含只覆盖 4 参 onFinal 的）继续编译、语义不变。
         */
        fun onFinalDetailed(
            text: String,
            startSec: Double,
            endSec: Double,
            ms: Long,
            detectedLang: String,
            capturedSide: SpeakerSide?
        ) = onFinalDetailed(text, startSec, endSec, ms, detectedLang)

        fun onLevel(level: Float, speaking: Boolean)
        fun onInfo(msg: String)
        /** 正在进行整句定稿推理（如云端上传识别）时回调，便于 UI 显示即时进度提示。 */
        fun onFinalPending(pending: Boolean) {}
    }

    /** 双语双按钮模式下可动态指定本句识别语种；null 表示沿用引擎默认配置。 */
    @Volatile var languageOverride: String? = null

    /**
     * 当前说话人一侧（仅双按钮模式有意义）。
     * 与 [languageOverride] 一起在 [submitFinal] 调用时快照，避免异步推理回调时已切到另一侧而串台。
     */
    @Volatile var speakerSide: SpeakerSide? = null

    /**
     * 极速批处理模式下抑制草稿预览与草稿音频缓存积累，避免长文件批处理期间无谓推理和内存增长。
     */
    @Volatile var suppressPreview: Boolean = false

    private val chunks = ArrayList<FloatArray>()
    private var bufferedSamples = 0
    private val bufferedLock = Any()
    private val speaking = AtomicBoolean(false)
    private val totalSamples = AtomicLong(0)
    private val previewBusy = AtomicBoolean(false)
    private val pendingFinals = AtomicInteger(0)

    private var worker: ExecutorService? = null
    private var previewer: ScheduledExecutorService? = null
    private var running = false
    @Volatile private var onlineStream: OnlineStreamHandle? = null
    private var streamProcessedSamples = 0L
    private var streamSegStartSample = 0L
    private var lastStreamText = ""

    private val minPreviewSamples = (settings.minPreviewSec * SAMPLE_RATE).toInt().coerceAtLeast(3200)

    fun start() {
        if (running) return
        running = true
        worker = Executors.newSingleThreadExecutor { r -> Thread(r, "asr-worker").apply { isDaemon = true } }
        if (onlineAdapter != null) {
            onlineStream = onlineAdapter.open()
            streamProcessedSamples = 0L
            streamSegStartSample = 0L
            lastStreamText = ""
            // 流式模型由 stepOnline 直接在文本变化时触发 onDraft，不启动 500ms 定时轮询
            return
        }
        if (settings.rollingPreview && settings.kind != ModelKind.CLOUD) {
            val ex = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "asr-preview").apply { isDaemon = true }
            }
            previewer = ex
            ex.scheduleWithFixedDelay(
                { tickPreview() },
                settings.previewIntervalMs.toLong(),
                settings.previewIntervalMs.toLong(),
                TimeUnit.MILLISECONDS
            )
        }
    }

    /** 采集线程调用；pcm 为 16k 单声道 PCM16 */
    fun accept(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        val f = Dsp.pcm16ToFloat(pcm)
        var peak = 0.0f
        for (v in f) { val a = Math.abs(v); if (a > peak) peak = a }

        if (onlineAdapter != null) {
            totalSamples.addAndGet(pcm.size.toLong())
            val nowSpeaking = peak > STREAM_SPEECH_PEAK_THRESHOLD
            speaking.set(nowSpeaking)
            val ex = worker
            if (ex != null && running && onlineStream != null) {
                val capturedSide = speakerSide
                runCatching {
                    ex.submit {
                        val s = onlineStream ?: return@submit
                        try {
                            val res = s.step(f)
                            streamProcessedSamples += f.size
                            val segDurSec = (streamProcessedSamples - streamSegStartSample)
                                .coerceAtLeast(0L) / SAMPLE_RATE.toDouble()
                            if (!res.isEndpoint && !suppressPreview &&
                                res.text.isNotEmpty() && res.text != lastStreamText
                            ) {
                                lastStreamText = res.text
                                listener.onDraft(res.text, res.ms, segDurSec)
                            }
                            if (res.isEndpoint) {
                                val startSec = streamSegStartSample / SAMPLE_RATE.toDouble()
                                val endSec = streamProcessedSamples / SAMPLE_RATE.toDouble()
                                if (res.text.isNotBlank()) {
                                    dispatchFinal(
                                        listener,
                                        TranscribeResult(res.text, res.ms, ""),
                                        startSec,
                                        endSec,
                                        capturedSide
                                    )
                                }
                                s.reset()
                                lastStreamText = ""
                                streamSegStartSample = streamProcessedSamples
                            }
                        } catch (t: Throwable) {
                            listener.onInfo("stream 失败：${t.message}")
                        }
                    }
                }
            }
            listener.onLevel(peak, nowSpeaking)
            return
        }

        vadAdapter.acceptWaveform(f)
        totalSamples.addAndGet(pcm.size.toLong())

        val nowSpeaking = vadAdapter.isSpeechDetected()
        speaking.set(nowSpeaking)
        if (nowSpeaking && !suppressPreview) {
            synchronized(bufferedLock) {
                chunks.add(f)
                bufferedSamples += f.size
            }
        }
        drainSegments()
        listener.onLevel(peak, nowSpeaking)
    }

    private fun drainSegments() {
        var guard = 0
        while (!vadAdapter.empty() && guard++ < 32) {
            val seg = runCatching { vadAdapter.front() }.getOrNull() ?: break
            val samples = seg.samples.copyOf()
            val start = seg.start
            runCatching { vadAdapter.pop() }
            synchronized(bufferedLock) { chunks.clear(); bufferedSamples = 0 }
            if (samples.size >= 3200) submitFinal(samples, start.toDouble() / 16000.0)
        }
    }

    private fun submitFinal(samples: FloatArray, startSec: Double) {
        val ex = worker ?: return
        // 关键：语种与说话人都在**提交时**快照。worker 是单线程异步推理，
        // 等它跑完可能用户已经切到另一侧；用快照才能保证音频归属不串台。
        val activeLanguageOverride = languageOverride
        val capturedSide = speakerSide
        val pendingCount = pendingFinals.incrementAndGet()
        if (pendingCount == 1) listener.onFinalPending(true)
        val endSec = startSec + samples.size / SAMPLE_RATE.toDouble()
        try {
            ex.submit {
                try {
                    val r = transcribeFn(samples, activeLanguageOverride)
                    dispatchFinal(listener, r, startSec, endSec, capturedSide)
                } catch (t: Throwable) {
                    listener.onInfo("final 失败：${t.message}")
                } finally {
                    if (pendingFinals.decrementAndGet() <= 0) {
                        listener.onFinalPending(false)
                    }
                }
            }
        } catch (_: Throwable) {
            if (pendingFinals.decrementAndGet() <= 0) {
                listener.onFinalPending(false)
            }
        }
    }

    internal fun tickPreview() {
        if (onlineAdapter != null) return
        if (suppressPreview) return
        if (!canRunPreview(running, speaking.get(), previewBusy.get(), pendingFinals.get(), suppressPreview)) return
        val snapshot: FloatArray
        synchronized(bufferedLock) {
            if (bufferedSamples < minPreviewSamples) return
            snapshot = tailWindow(chunks, MAX_PREVIEW_SAMPLES)
            if (snapshot.isEmpty()) return
        }
        val ex = worker ?: return
        if (!previewBusy.compareAndSet(false, true)) return
        val activeLanguageOverride = languageOverride
        try {
            ex.submit {
                try {
                    if (suppressPreview || pendingFinals.get() > 0) return@submit
                    val r = transcribeFn(snapshot, activeLanguageOverride)
                    if (!suppressPreview && r.text.isNotBlank() && pendingFinals.get() == 0) {
                        listener.onDraft(r.text, r.ms, snapshot.size / SAMPLE_RATE.toDouble())
                    }
                } catch (_: Throwable) {
                } finally {
                    previewBusy.set(false)
                }
            }
        } catch (_: Throwable) {
            previewBusy.set(false)
        }
    }

    /** 手动定稿：流式走 flushOnline 吐出尾段，离线走 VAD flush + 残余缓存 */
    fun flush() {
        if (onlineAdapter != null) {
            val ex = worker ?: return
            val capturedSide = speakerSide
            pendingFinals.incrementAndGet()
            try {
                ex.submit {
                    try {
                        val s = onlineStream ?: return@submit
                        val res = s.flush()
                        val startSec = streamSegStartSample / SAMPLE_RATE.toDouble()
                        val endSec = maxOf(startSec, streamProcessedSamples / SAMPLE_RATE.toDouble())
                        if (res.text.isNotBlank()) {
                            dispatchFinal(
                                listener,
                                TranscribeResult(res.text, res.ms, ""),
                                startSec,
                                endSec,
                                capturedSide
                            )
                        }
                        lastStreamText = ""
                        streamSegStartSample = streamProcessedSamples
                    } catch (t: Throwable) {
                        listener.onInfo("flush 失败：${t.message}")
                    } finally {
                        pendingFinals.decrementAndGet()
                    }
                }
            } catch (_: Throwable) {
                pendingFinals.decrementAndGet()
            }
            return
        }
        runCatching { vadAdapter.flush() }
        drainSegments()
        var tail = FloatArray(0)
        synchronized(bufferedLock) {
            if (bufferedSamples >= 3200) {
                tail = tailWindow(chunks, Int.MAX_VALUE)
            }
            chunks.clear(); bufferedSamples = 0
        }
        if (tail.isNotEmpty()) {
            val start = (totalSamples.get() - tail.size).coerceAtLeast(0) / SAMPLE_RATE.toDouble()
            submitFinal(tail, start)
        }
    }

    /**
     * 切换双语对话的说话人一侧。
     *
     * 顺序是关键：**先用旧的 languageOverride / speakerSide 把残留音频 flush 定稿**，
     * 再更新字段。[flush] 同步走到 [submitFinal]，快照发生在这里的调用线程上，
     * 因此旧段音频严格归属旧说话人，之后提交的新段严格归属新说话人。
     * 旧代码在 UI 层「先 flush 再改 activeSpeakerSide」也看似如此，但 UI 层的
     * activeSpeakerSide 不在 worker 回调里快照，推理完成后读到的是新值，于是串台。
     */
    fun switchSpeaker(newLanguageOverride: String?, newSide: SpeakerSide?) {
        val (lang, side) = switchSpeakerState(
            oldLanguageOverride = languageOverride,
            oldSide = speakerSide,
            newLanguageOverride = newLanguageOverride,
            newSide = newSide
        ) { _, _ -> flush() }
        languageOverride = lang
        speakerSide = side
    }

    fun reset() {
        synchronized(bufferedLock) { chunks.clear(); bufferedSamples = 0 }
        totalSamples.set(0)
        if (onlineAdapter != null) {
            val ex = worker
            if (ex != null && running) {
                runCatching {
                    ex.submit {
                        onlineStream?.reset()
                        streamProcessedSamples = 0L
                        streamSegStartSample = 0L
                        lastStreamText = ""
                    }
                }
            } else {
                runCatching { onlineStream?.reset() }
                streamProcessedSamples = 0L
                streamSegStartSample = 0L
                lastStreamText = ""
            }
            return
        }
        runCatching { vadAdapter.reset() }
    }

    internal fun bufferedSampleCount(): Int = synchronized(bufferedLock) { bufferedSamples }

    internal fun hasPreviewer(): Boolean = previewer != null

    internal fun isStreamingMode(): Boolean = onlineAdapter != null

    fun stop() {
        running = false
        runCatching { previewer?.shutdownNow() }
        previewer = null
        val w = worker
        worker = null
        val streamToRelease = onlineStream
        onlineStream = null
        if (w != null) {
            if (streamToRelease != null) {
                runCatching {
                    w.execute {
                        runCatching { streamToRelease.release() }
                    }
                }
            }
            runCatching { w.shutdown() }
            val terminated = runCatching { w.awaitTermination(3, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!terminated) {
                // Worker is still running native inference; do NOT release stream on caller thread
                // to avoid native use-after-free. The queued release task will run when inference exits.
                runCatching { w.shutdownNow() }
            }
        } else if (streamToRelease != null) {
            runCatching { streamToRelease.release() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val STREAM_SPEECH_PEAK_THRESHOLD = 0.015f

        /** 草稿轨只截取最近 6 秒窗口（96,000 samples），避免长句每 500 ms 全量重解码 */
        const val MAX_PREVIEW_SAMPLES = 6 * SAMPLE_RATE

        /**
         * 从分片列表尾部截取最多 [maxSamples] 个采样（纯逻辑，不拷贝被裁掉的头部）。
         */
        internal fun tailWindow(chunks: List<FloatArray>, maxSamples: Int = MAX_PREVIEW_SAMPLES): FloatArray {
            if (maxSamples <= 0 || chunks.isEmpty()) return FloatArray(0)
            var total = 0
            for (c in chunks) total += c.size
            if (total <= 0) return FloatArray(0)
            val take = minOf(total, maxSamples)
            var skip = total - take
            val out = FloatArray(take)
            var outOff = 0
            for (c in chunks) {
                if (skip >= c.size) {
                    skip -= c.size
                    continue
                }
                val len = c.size - skip
                System.arraycopy(c, skip, out, outOff, len)
                outOff += len
                skip = 0
            }
            return out
        }

        internal fun canRunPreview(
            running: Boolean,
            speaking: Boolean,
            previewBusy: Boolean,
            pendingFinals: Int,
            suppressPreview: Boolean = false,
        ): Boolean = !suppressPreview && running && speaking && !previewBusy && pendingFinals <= 0

        /** 分发单次定稿结果到 Listener（纯逻辑，便于 JVM 单测验证默认回调回落与 capturedSide 透传）。 */
        internal fun dispatchFinal(
            listener: Listener,
            result: TranscribeResult,
            startSec: Double,
            endSec: Double,
            capturedSide: SpeakerSide? = null
        ) {
            if (result.text.isNotBlank()) {
                listener.onFinalDetailed(result.text, startSec, endSec, result.ms, result.detectedLang, capturedSide)
            }
            listener.onInfo("final ${result.ms}ms RTF ${Fmt.rtf(result.ms, endSec - startSec)}")
        }

        /**
         * 计算切换说话人后的新状态：先以旧状态执行 [flushWith]（定稿残留音频），再返回新状态。
         * 抽成纯函数是为了在 JVM 单测里锁住「先 flush 旧状态、后写新状态」这个顺序。
         */
        internal fun switchSpeakerState(
            oldLanguageOverride: String?,
            oldSide: SpeakerSide?,
            newLanguageOverride: String?,
            newSide: SpeakerSide?,
            flushWith: (languageOverride: String?, side: SpeakerSide?) -> Unit
        ): Pair<String?, SpeakerSide?> {
            flushWith(oldLanguageOverride, oldSide)
            return newLanguageOverride to newSide
        }
    }
}

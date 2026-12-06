package com.yg.frenchasr.asr

import com.k2fsa.sherpa.onnx.Vad
import com.yg.frenchasr.audio.Dsp
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.Fmt
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 双轨准实时管线：
 *  - Silero VAD 切段；
 *  - 轨道 1：说话期间每隔 interval 用当前缓存刷草稿（上次推理未完成则跳过本次 tick）；
 *  - 轨道 2：VAD 吐出一个完整语音段（或手动 flush）时做一次定稿推理。
 * 推理全部丢到单线程 worker 串行执行，绝不阻塞采集线程。
 */
class Pipeline(
    private val engine: SherpaEngine,
    private val vad: Vad,
    private val settings: AsrSettings,
    private val listener: Listener
) {

    interface Listener {
        fun onDraft(text: String, ms: Long, audioSec: Double)
        fun onFinal(text: String, startSec: Double, endSec: Double, ms: Long)
        fun onLevel(level: Float, speaking: Boolean)
        fun onInfo(msg: String)
    }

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

    private val minPreviewSamples = (settings.minPreviewSec * SAMPLE_RATE).toInt().coerceAtLeast(3200)

    fun start() {
        if (running) return
        running = true
        worker = Executors.newSingleThreadExecutor { r -> Thread(r, "asr-worker").apply { isDaemon = true } }
        if (settings.rollingPreview) {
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

        vad.acceptWaveform(f)
        totalSamples.addAndGet(pcm.size.toLong())

        val nowSpeaking = vad.isSpeechDetected()
        speaking.set(nowSpeaking)
        if (nowSpeaking) {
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
        while (!vad.empty() && guard++ < 32) {
            val seg = runCatching { vad.front() }.getOrNull() ?: break
            val samples = seg.samples?.copyOf() ?: FloatArray(0)
            val start = seg.start
            runCatching { vad.pop() }
            synchronized(bufferedLock) { chunks.clear(); bufferedSamples = 0 }
            if (samples.size >= 3200) submitFinal(samples, start.toDouble() / 16000.0)
        }
    }

    private fun submitFinal(samples: FloatArray, startSec: Double) {
        val ex = worker ?: return
        pendingFinals.incrementAndGet()
        val endSec = startSec + samples.size / SAMPLE_RATE.toDouble()
        try {
            ex.submit {
                try {
                    val (text, ms) = engine.transcribe(samples)
                    if (text.isNotBlank()) listener.onFinal(text, startSec, endSec, ms)
                    listener.onInfo("final ${ms}ms RTF ${Fmt.rtf(ms, endSec - startSec)}")
                } catch (t: Throwable) {
                    listener.onInfo("final 失败：${t.message}")
                } finally {
                    pendingFinals.decrementAndGet()
                }
            }
        } catch (_: Throwable) {
            pendingFinals.decrementAndGet()
        }
    }

    private fun tickPreview() {
        if (!canRunPreview(running, speaking.get(), previewBusy.get(), pendingFinals.get())) return
        val snapshot: FloatArray
        synchronized(bufferedLock) {
            if (bufferedSamples < minPreviewSamples) return
            snapshot = tailWindow(chunks, MAX_PREVIEW_SAMPLES)
            if (snapshot.isEmpty()) return
        }
        val ex = worker ?: return
        if (!previewBusy.compareAndSet(false, true)) return
        try {
            ex.submit {
                try {
                    if (pendingFinals.get() > 0) return@submit
                    val (text, ms) = engine.transcribe(snapshot)
                    if (text.isNotBlank() && pendingFinals.get() == 0) {
                        listener.onDraft(text, ms, snapshot.size / SAMPLE_RATE.toDouble())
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

    /** 手动定稿：把 VAD 里的尾巴和缓存都吐出来 */
    fun flush() {
        runCatching { vad.flush() }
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

    fun reset() {
        synchronized(bufferedLock) { chunks.clear(); bufferedSamples = 0 }
        runCatching { vad.reset() }
        totalSamples.set(0)
    }

    fun stop() {
        running = false
        runCatching { previewer?.shutdownNow() }
        runCatching { worker?.shutdown() }
        runCatching { worker?.awaitTermination(3, TimeUnit.SECONDS) }
        previewer = null
        worker = null
    }

    companion object {
        const val SAMPLE_RATE = 16000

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
        ): Boolean = running && speaking && !previewBusy && pendingFinals <= 0
    }
}

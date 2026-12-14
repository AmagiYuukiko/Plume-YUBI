package com.yg.frenchasr.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * 系统声音内录（Android 10+ AudioPlaybackCapture）。
 *
 * 只有允许被捕获的 App（大多媒体类）才有声音进来；运营商电话、微信/QQ 语音等
 * 会在系统底层把内录静音，于是「看起来在录，其实全是 0」。这里用「连续静音块计数」
 * 做兜底探测：攒满 [SILENCE_ALERT_CHUNKS]（35 块 × 0.1 s = **3.5 秒**，落在
 * 业界 3–5 秒的静音判定最佳实践区间）就回调一次，让 UI 提示「一键切外放拾音」。
 *
 * @param onPcm 采集到的 PCM（16 kHz / 单声道 / 16 bit）。
 * @param onError 失败或静音提示等人类可读文案（会直接 toast）。
 * @param onSilenceDetected 可选：检测到连续静音时回调**已静音秒数**（如 `3.5`）。
 *   回调发生在采集线程，UI 侧需自行 `post` 回主线程；默认 `null`，旧调用方无需改动即可保持行为不变。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class PlaybackCapture(
    private val ctx: Context,
    private val onPcm: (ShortArray) -> Unit,
    private val onError: (String) -> Unit,
    private val onSilenceDetected: ((Double) -> Unit)? = null
) {

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(mp: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onError("系统内录需要 Android 10 及以上")
            return false
        }
        stop()
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }
        var registeredCb = false
        var rec: AudioRecord? = null
        var started = false
        try {
            runCatching {
                mp.registerCallback(cb, null)
                registeredCb = true
            }

            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            rec = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, CHUNK * 2 * 4))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                onError("内录初始化失败（系统不允许该来源）")
                return false
            }

            rec.startRecording()
            projection = mp
            callback = if (registeredCb) cb else null
            record = rec
            running = true
            started = true
        } catch (t: Throwable) {
            onError("创建内录失败：${t.message}")
            return false
        } finally {
            if (!started) {
                rec?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
                if (registeredCb) {
                    runCatching { mp.unregisterCallback(cb) }
                }
                runCatching { mp.stop() }
            }
        }

        val activeRec = rec!!
        thread = Thread({
            val buf = ShortArray(CHUNK)
            // 连续全零块计数：1600 样本 @ 16 kHz = 0.1 s/块，35 块 = 3.5 s
            var silentChunks = 0
            // 本轮静音是否已经提醒过：避免同一次长静音每 0.1 s 刷一条 toast
            var alertedThisRun = false
            // 跨轮冷却：防止「响一下又静音」的抖动把提示刷屏（15 s 内最多提醒一次）
            var lastAlertAtMs = 0L

            while (running) {
                val n = activeRec.read(buf, 0, CHUNK)
                if (!running) break
                if (n > 0) {
                    var peak = 0
                    val chunk = ShortArray(n)
                    for (i in 0 until n) {
                        val s = buf[i]
                        chunk[i] = s
                        val absVal = kotlin.math.abs(s.toInt())
                        if (absVal > peak) peak = absVal
                    }

                    if (peak == 0) {
                        silentChunks++
                        if (silentChunks >= SILENCE_ALERT_CHUNKS && !alertedThisRun) {
                            val now = SystemClock.elapsedRealtime()
                            val cooledDown = lastAlertAtMs == 0L ||
                                now - lastAlertAtMs >= SILENCE_ALERT_COOLDOWN_MS
                            if (cooledDown) {
                                lastAlertAtMs = now
                                alertedThisRun = true
                                onSilenceDetected?.invoke(silentChunks * (CHUNK.toDouble() / SAMPLE_RATE))
                                onError(SILENCE_HINT)
                            }
                        }
                    } else {
                        // 重新有声音：本轮计数归零，下一次静音可以再次提醒
                        silentChunks = 0
                        alertedThisRun = false
                    }
                    if (running) {
                        onPcm(chunk)
                    }
                } else if (n < 0) {
                    Log.w(TAG, "playback capture read error $n")
                    break
                }
            }
        }, "playback-capture").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        running = false
        val rec = record
        record = null
        rec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(400) }
        }
        val cb = callback
        callback = null
        val mp = projection
        projection = null
        if (cb != null && mp != null) {
            runCatching { mp.unregisterCallback(cb) }
        }
        runCatching { mp?.stop() }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK = 1600

        /** 35 块 × (1600 / 16000) s = 3.5 秒；3–5 秒是静音判定的最佳实践区间。 */
        const val SILENCE_ALERT_CHUNKS = 35

        /** 静音提醒冷却时间：15 秒内最多提示一次，避免 toast 刷屏。 */
        const val SILENCE_ALERT_COOLDOWN_MS = 15_000L

        /** 静音提示文案（含“静音”二字，`MainActivity` 依赖它触发浮窗一键切麦克风横幅）。 */
        const val SILENCE_HINT = "已连续静音 3.5 秒：当前应用可能禁止内录，可一键切外放拾音"

        private const val TAG = "PlaybackCapture"
    }
}

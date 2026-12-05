package com.yg.frenchasr.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * 系统声音内录（Android 10+ AudioPlaybackCapture）。
 * 只有允许被捕获的 App（大多媒体类）才有声音进来；不允许的会静默，界面上给提示。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class PlaybackCapture(
    private val ctx: Context,
    private val onPcm: (ShortArray) -> Unit,
    private val onError: (String) -> Unit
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
        projection = mp
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }
        callback = cb
        runCatching { mp.registerCallback(cb, null) }

        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord.Builder()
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
        } catch (t: Throwable) {
            onError("创建内录失败：${t.message}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("内录初始化失败（系统不允许该来源）")
            return false
        }
        record = rec
        running = true
        rec.startRecording()
        thread = Thread({
            val buf = ShortArray(CHUNK)
            var silentChunks = 0
            while (running) {
                val n = rec.read(buf, 0, CHUNK)
                if (n > 0) {
                    val chunk = if (n == CHUNK) buf.copyOf() else buf.copyOf(n)
                    var peak = 0
                    for (s in chunk) if (kotlin.math.abs(s.toInt()) > peak) peak = kotlin.math.abs(s.toInt())
                    if (peak == 0) silentChunks++ else silentChunks = 0
                    if (silentChunks == 50) onError("已经采集 5 秒静音：这个 App 可能不允许被内录")
                    onPcm(chunk)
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
        runCatching { thread?.join(400) }
        thread = null
        record?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        record = null
        callback?.let { cb -> runCatching { projection?.unregisterCallback(cb) } }
        callback = null
        runCatching { projection?.stop() }
        projection = null
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK = 1600
        private const val TAG = "PlaybackCapture"
    }
}

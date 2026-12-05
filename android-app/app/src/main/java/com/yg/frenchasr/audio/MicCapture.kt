package com.yg.frenchasr.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * 麦克风实时采集：16 kHz 单声道 PCM16，每 100 ms 回调一次。
 */
class MicCapture(private val onPcm: (ShortArray) -> Unit, private val onError: (String) -> Unit = {}) {

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            onError("设备不支持 16 kHz 录音")
            return false
        }
        val bufSize = maxOf(minBuf * 2, CHUNK * 2 * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
        } catch (t: Throwable) {
            onError("创建 AudioRecord 失败：${t.message}")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("AudioRecord 初始化失败（可能被其他 App 占用）")
            return false
        }
        record = rec
        running = true
        rec.startRecording()
        thread = Thread({
            val buf = ShortArray(CHUNK)
            while (running) {
                val n = rec.read(buf, 0, CHUNK)
                if (n > 0) {
                    onPcm(if (n == CHUNK) buf.copyOf() else buf.copyOf(n))
                } else if (n < 0) {
                    Log.w(TAG, "read error $n")
                    break
                }
            }
        }, "mic-capture").apply { isDaemon = true; start() }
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
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHUNK = 1600 // 100 ms
        private const val TAG = "MicCapture"
    }
}

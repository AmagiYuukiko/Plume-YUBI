package com.yg.frenchasr.audio

/** 线性插值重采样 + PCM16/Float 互转（与桌面端 resample_linear 一致的思路） */
object Dsp {

    fun pcm16ToFloat(samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset): FloatArray {
        val out = FloatArray(count)
        for (i in 0 until count) out[i] = samples[offset + i] / 32768.0f
        return out
    }

    fun floatToPcm16(samples: FloatArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val v = (samples[i] * 32767.0f).coerceIn(-32768f, 32767f)
            out[i] = v.toInt().toShort()
        }
        return out
    }

    /** 单声道下混（多声道交织数据） */
    fun downmixToMono(interleaved: FloatArray, channels: Int): FloatArray {
        if (channels <= 1) return interleaved
        val frames = interleaved.size / channels
        val out = FloatArray(frames)
        for (f in 0 until frames) {
            var acc = 0.0f
            for (c in 0 until channels) acc += interleaved[f * channels + c]
            out[f] = acc / channels
        }
        return out
    }

    fun resample(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate || input.isEmpty()) return input
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outLen = Math.max(1, (input.size / ratio).toInt())
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, input.size - 1)
            val i1 = (i0 + 1).coerceAtMost(input.size - 1)
            val frac = (pos - i0).toFloat()
            out[i] = input[i0] * (1 - frac) + input[i1] * frac
        }
        return out
    }

    /** 简单峰值归一化，避免 VAD 因音量过低不触发 */
    fun normalize(input: FloatArray, target: Float = 0.85f): FloatArray {
        var peak = 0.0f
        for (v in input) { val a = Math.abs(v); if (a > peak) peak = a }
        if (peak < 1e-4f) return input
        val g = (target / peak).coerceAtMost(8.0f)
        val out = FloatArray(input.size)
        for (i in input.indices) out[i] = (input[i] * g).coerceIn(-1f, 1f)
        return out
    }
}

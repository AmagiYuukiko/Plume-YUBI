package com.yg.frenchasr.audio

import kotlin.math.ceil
import kotlin.math.floor

/**
 * 有状态的流式线性重采样器：跨分块保持连续相位（[phase]）与上一块末尾样本（[prevSample]/[hasPrev]），
 * 确保分块重采样与整段重采样相位连续、无拼接爆音或掉点。
 */
class StreamingResampler(val fromRate: Int, val toRate: Int) {

    private var phase: Double = 0.0
    private var prevSample: Float = 0f
    private var hasPrev: Boolean = false

    init {
        require(fromRate > 0) { "fromRate must be > 0, got $fromRate" }
        require(toRate > 0) { "toRate must be > 0, got $toRate" }
    }

    fun reset() {
        phase = 0.0
        prevSample = 0f
        hasPrev = false
    }

    fun process(input: FloatArray, offset: Int = 0, length: Int = input.size - offset): FloatArray {
        require(offset >= 0 && length >= 0 && offset + length <= input.size) {
            "invalid slice offset=$offset length=$length size=${input.size}"
        }
        if (length == 0) return FloatArray(0)
        if (fromRate == toRate) {
            return if (offset == 0 && length == input.size) {
                input
            } else {
                input.copyOfRange(offset, offset + length)
            }
        }

        val ratio = fromRate.toDouble() / toRate.toDouble()
        val limit = (length - 1).toDouble()
        var pos = phase
        if (pos >= limit) {
            prevSample = input[offset + length - 1]
            hasPrev = true
            phase = (pos - length).coerceAtLeast(-1.0)
            return FloatArray(0)
        }

        val est = ceil((limit - pos) / ratio).toInt().coerceAtLeast(1)
        var out = FloatArray(est)
        var count = 0

        while (true) {
            pos = phase + count * ratio
            if (pos >= limit) break
            var i0 = floor(pos).toInt()
            if (i0 < 0 && !hasPrev) i0 = 0
            if (i0 < -1) i0 = -1
            val i1 = (i0 + 1).coerceAtMost(length - 1)
            val frac = (pos - i0).toFloat()
            val s0 = if (i0 < 0) prevSample else input[offset + i0]
            val s1 = input[offset + i1]
            if (count == out.size) {
                out = out.copyOf(out.size + 4)
            }
            out[count++] = s0 * (1f - frac) + s1 * frac
        }

        prevSample = input[offset + length - 1]
        hasPrev = true
        phase = (pos - length).coerceAtLeast(-1.0)
        return if (count == out.size) out else out.copyOf(count)
    }
}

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

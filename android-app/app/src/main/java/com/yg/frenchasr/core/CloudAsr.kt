package com.yg.frenchasr.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 联网线上语音识别（Gemini Audio）纯逻辑层（零 Android 依赖，可 JVM 单元测试）：
 *  - 16 kHz 单声道 FloatArray → 标准 PCM16 WAV 字节流；
 *  - 纯 Kotlin RFC 4648 Base64 编码；
 *  - Gemini `generateContent`（audio/wav inlineData + JSON Schema）请求体拼装与响应解析。
 */
object CloudAsr {

    const val SAMPLE_RATE = 16000

    data class ParsedTranscript(
        val text: String,
        val detectedLang: String
    )

    /**
     * 将归一化浮点音频（-1f..1f）编码为 16-bit PCM 单声道 WAV 字节数组。
     * 头部严格 44 字节 RIFF/WAVE，体积小且被所有主流云端语音 API 原生支持。
     */
    fun encodeWavPcm16(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val numSamples = samples.size
        val dataBytes = numSamples * 2
        val totalSize = 44 + dataBytes
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF header
        buf.put('R'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put('F'.code.toByte())
        buf.putInt(36 + dataBytes)
        buf.put('W'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('V'.code.toByte())
        buf.put('E'.code.toByte())

        // fmt chunk
        buf.put('f'.code.toByte())
        buf.put('m'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put(' '.code.toByte())
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // PCM format = 1
        buf.putShort(1) // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2) // byte rate
        buf.putShort(2) // block align
        buf.putShort(16) // bits per sample

        // data chunk
        buf.put('d'.code.toByte())
        buf.put('a'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put('a'.code.toByte())
        buf.putInt(dataBytes)

        for (v in samples) {
            val clamped = when {
                v.isNaN() -> 0f
                v > 1f -> 1f
                v < -1f -> -1f
                else -> v
            }
            val pcm = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            buf.putShort(pcm)
        }
        return buf.array()
    }

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** 标准 RFC 4648 Base64 编码（无换行、零 android.util.Base64 依赖） */
    fun base64Encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0

            out.append(B64_CHARS[b0 ushr 2])
            out.append(B64_CHARS[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (has1) B64_CHARS[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (has2) B64_CHARS[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    /** 构造云端语音转写的系统提示词：要求忠实原语种转写、自动补标点、不翻译、不编造静音内容。 */
    fun systemPrompt(
        bilingualConfig: BilingualConfig? = null,
        contextPrompt: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("你是高精度多语种语音转写引擎（ASR）。请将音频中的人声忠实转写为文字。\n")
        sb.append("规则：\n")
        sb.append("1) 保持说话人使用的原语种逐字转写，并补全自然标点与大小写，绝对不要翻译成其他语言；\n")
        sb.append("2) 若音频仅为静音、呼吸或环境噪音而无清晰人声，text 与 lang 必须返回空字符串 \"\"，绝不要编造内容；\n")
        sb.append("3) lang 输出识别出的 ISO 639-1 两位小写语言码（如 zh / fr / en / ja / de / es）；\n")
        if (bilingualConfig != null && bilingualConfig.enabled) {
            val a = bilingualConfig.langA
            val b = bilingualConfig.langB
            sb.append("4) 当前为双语对话场景，说话人主要使用 ")
                .append(Gemini.targetName(a)).append('（').append(a).append("）与 ")
                .append(Gemini.targetName(b)).append('（').append(b).append("），请优先准确辨别这两种语种；\n")
        }
        val prompt = contextPrompt.trim()
        if (prompt.isNotEmpty()) {
            sb.append("参考术语/人名/对话背景（仅作拼写参考，音频未提及则不要输出）：\n")
                .append(prompt.take(800))
                .append('\n')
        }
        sb.append("只输出 JSON，字段为 text 与 lang，不要任何额外解释。")
        return sb.toString()
    }

    /** 组装 Gemini multimodal `generateContent` 请求 JSON。 */
    fun requestBody(
        wavBytes: ByteArray,
        bilingualConfig: BilingualConfig? = null,
        contextPrompt: String = ""
    ): String {
        val schema = mapOf(
            "type" to "OBJECT",
            "properties" to mapOf(
                "text" to mapOf("type" to "STRING"),
                "lang" to mapOf("type" to "STRING")
            ),
            "required" to listOf("text", "lang")
        )
        val body = linkedMapOf<String, Any?>(
            "systemInstruction" to mapOf(
                "parts" to listOf(mapOf("text" to systemPrompt(bilingualConfig, contextPrompt)))
            ),
            "contents" to listOf(
                mapOf(
                    "role" to "user",
                    "parts" to listOf(
                        mapOf(
                            "inlineData" to mapOf(
                                "mimeType" to "audio/wav",
                                "data" to base64Encode(wavBytes)
                            )
                        ),
                        mapOf("text" to "请转写这段音频并返回 JSON。")
                    )
                )
            ),
            "generationConfig" to mapOf(
                "temperature" to 0.0,
                "responseMimeType" to "application/json",
                "responseSchema" to schema
            )
        )
        return MiniJson.stringify(body)
    }

    /** 解析云端返回的 JSON 文本，兼容 ```json 围栏与裸文本回落。 */
    fun parseResponse(raw: String?): ParsedTranscript {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ParsedTranscript("", "")
        val cleaned = Gemini.stripFences(trimmed)
        val parsed = runCatching { MiniJson.parse(cleaned) }.getOrNull()
        if (parsed is Map<*, *>) {
            val text = (MiniJson.path(parsed, "text") ?: "").trim()
            val lang = BilingualRouter.normalizeLangCode(MiniJson.path(parsed, "lang"))
            return ParsedTranscript(text, lang)
        }
        // 非 JSON 回落：忽略明显的错误提示样式，否则按纯文本保留
        return ParsedTranscript(cleaned, "")
    }
}

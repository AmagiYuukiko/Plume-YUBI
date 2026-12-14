package com.yg.frenchasr.cloud

import com.yg.frenchasr.asr.TranscribeResult
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.CloudAsr
import com.yg.frenchasr.core.Gemini
import com.yg.frenchasr.core.MiniJson

/**
 * 联网线上语音识别客户端（复用 Gemini API Key、代理配置与零依赖 HttpClient）。
 *
 * 供 Pipeline 单线程 worker 同步调用：将 VAD 切出的 16 kHz 单声道音频编码为 PCM16 WAV，
 * 上传至 Gemini multimodal `generateContent` 接口完成多语自动转写。
 */
class CloudAsrClient(
    private val apiKeyProvider: () -> String,
    private val onStatus: ((String) -> Unit)? = null,
    private val cloudConsentProvider: () -> Boolean = { false }
) {

    fun transcribe(samples: FloatArray, settings: AsrSettings): TranscribeResult {
        if (samples.size < MIN_SAMPLES) return TranscribeResult("", 0L)
        if (!cloudConsentProvider()) {
            val message = "云端识别已拒绝：请先在设置中同意将音频发送到云端服务"
            onStatus?.invoke(message)
            throw IllegalStateException(message)
        }
        val key = apiKeyProvider().trim()
        if (key.isEmpty()) {
            onStatus?.invoke("云端识别未填写 Gemini API Key，请前往工作台「翻译与参数」配置")
            return TranscribeResult("", 0L)
        }
        val t0 = System.currentTimeMillis()
        val wav = CloudAsr.encodeWavPcm16(samples, CloudAsr.SAMPLE_RATE)
        val body = CloudAsr.requestBody(
            wavBytes = wav,
            bilingualConfig = if (settings.bilingualMode) settings.bilingualConfig else null,
            contextPrompt = settings.prompt
        )
        val url = Gemini.endpoint(settings.geminiModel)

        var attempt = 0
        var lastErr = ""
        while (attempt < 2) {
            attempt++
            val res = runCatching {
                HttpClient.postJson(
                    url = url,
                    body = body,
                    proxyUrl = settings.proxyUrl,
                    headers = mapOf("x-goog-api-key" to key),
                    connectTimeoutMs = CONNECT_TIMEOUT_MS,
                    readTimeoutMs = READ_TIMEOUT_MS
                )
            }
            val (status, resp) = res.getOrElse { -1 to (it.message ?: "网络连接失败") }
            if (status in 200..299) {
                val parsed = CloudAsr.parseResponse(extractText(resp))
                return TranscribeResult(
                    text = parsed.text,
                    ms = System.currentTimeMillis() - t0,
                    detectedLang = parsed.detectedLang
                )
            }
            lastErr = when (status) {
                401, 403 -> "云端识别鉴权失败（HTTP $status），请检查 API Key"
                429 -> "云端识别触发频率限制（HTTP 429），请稍后重试"
                -1 -> "云端识别连接失败：$resp"
                else -> "云端识别错误（HTTP $status）：${resp.take(120)}"
            }
            if (!Gemini.retryable(status)) break
            if (attempt < 2) {
                runCatching { Thread.sleep(RETRY_DELAY_MS) }
            }
        }
        if (lastErr.isNotBlank()) onStatus?.invoke(lastErr)
        return TranscribeResult("", System.currentTimeMillis() - t0)
    }

    private fun extractText(body: String): String {
        val root = runCatching { MiniJson.parse(body) }.getOrNull()
        MiniJson.path(root, "candidates", "0", "content", "parts", "0", "text")?.let { return it }
        MiniJson.path(root, "error", "message")?.let { return it }
        return body.take(400)
    }

    companion object {
        private const val MIN_SAMPLES = 3200 // 0.2s @ 16kHz
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val RETRY_DELAY_MS = 800L
    }
}

package com.yg.frenchasr.cloud

import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.Gemini
import com.yg.frenchasr.core.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Gemini REST 调用（纯 HttpURLConnection，不引 okhttp）。
 * 15s 超时；429/5xx/网络错误自动重试 1 次，重试用协程 [delay]（不占住线程）。
 * 连接与代理构建统一走 [HttpClient]。
 */
class GeminiClient(private val apiKeyProvider: () -> String) {

    data class Result(
        val ok: Boolean,
        val correctedSource: String = "",
        val translation: String = "",
        val error: String = "",
        val ms: Long = 0,
        val model: String = "",
        val target: String = "",
        val status: Int = 0
    )

    data class Probe(
        val ok: Boolean,
        val reachable: Boolean,
        val status: Int,
        val ms: Long,
        val message: String,
        val proxy: String,
        val sample: String = ""
    )

    suspend fun translate(
        text: String,
        settings: AsrSettings,
        history: List<String>,
        targetLangOverride: String? = null,
        sourceLangOverride: String? = null
    ): Result = withContext(Dispatchers.IO) {
        val target = targetLangOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.targetLang
        val source = sourceLangOverride?.trim()?.takeIf { it.isNotEmpty() }
        val key = apiKeyProvider()
        if (key.isBlank()) {
            return@withContext Result(ok = false, error = "未填写 Gemini API Key", model = settings.geminiModel, target = target)
        }
        val t0 = System.currentTimeMillis()
        var attempt = 0
        var lastErr = ""
        while (attempt < 2) {
            attempt++
            val r = runCatching {
                postJson(
                    Gemini.endpoint(settings.geminiModel),
                    key,
                    Gemini.requestBody(text, target, settings.prompt, history, sourceLang = source),
                    settings.proxyUrl
                )
            }
            val (status, body) = r.getOrElse { -1 to (it.message ?: "网络错误") }
            if (status in 200..299) {
                val parsed = Gemini.parseResponse(extractText(body))
                return@withContext Result(
                    ok = true,
                    correctedSource = parsed.correctedSource,
                    translation = parsed.translation,
                    ms = System.currentTimeMillis() - t0,
                    model = settings.geminiModel,
                    target = target,
                    status = status
                )
            }
            lastErr = "HTTP $status: " + body.take(180)
            if (!Gemini.retryable(status)) break
            if (attempt < 2) delay(RETRY_DELAY_MS)
        }
        Result(ok = false, error = lastErr, ms = System.currentTimeMillis() - t0, model = settings.geminiModel, target = target)
    }

    suspend fun testConnection(settings: AsrSettings): Probe = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()
        val body = MiniJson.stringify(
            mapOf("contents" to listOf(mapOf("parts" to listOf(mapOf("text" to "ping")))))
        )
        val t0 = System.currentTimeMillis()
        val proxyDesc = if (settings.proxyUrl.isBlank()) "系统/直连" else settings.proxyUrl
        val r = runCatching { postJson(Gemini.endpoint(settings.geminiModel), key, body, settings.proxyUrl) }
        val ms = System.currentTimeMillis() - t0
        if (r.isFailure) {
            return@withContext Probe(false, false, -1, ms, "无法连接：" + (r.exceptionOrNull()?.message ?: "未知错误"), proxyDesc)
        }
        val (status, resp) = r.getOrNull()!!
        val reachable = status in 200..299 || status == 400 || status == 401 || status == 403 || status == 429
        val msg = when {
            status in 200..299 -> "连接正常（返回 pong）"
            status == 403 || status == 401 -> "网络可达，Key 无效或未授权（HTTP $status）"
            status == 400 -> "网络可达（HTTP 400，通常是 Key 缺失或模型名不对）"
            status == 429 -> "网络可达，已触发配额限制（HTTP 429）"
            else -> "HTTP $status"
        }
        Probe(reachable, reachable, status, ms, msg, proxyDesc, extractText(resp).take(60))
    }

    private fun postJson(url: String, key: String, body: String, proxyUrl: String): Pair<Int, String> =
        HttpClient.postJson(
            url = url,
            body = body,
            proxyUrl = proxyUrl,
            headers = buildMap {
                if (key.isNotBlank()) put("x-goog-api-key", key)
            }
        )

    /** 从 generateContent 响应里取 candidates[0].content.parts[0].text */
    fun extractText(body: String): String {
        val root = runCatching { MiniJson.parse(body) }.getOrNull()
        MiniJson.path(root, "candidates", "0", "content", "parts", "0", "text")?.let { return it }
        MiniJson.path(root, "error", "message")?.let { return it }
        return body.take(400)
    }

    companion object {
        /** 两次尝试之间的等待，纯协程挂起，不再 Thread.sleep */
        const val RETRY_DELAY_MS = 1200L
    }
}

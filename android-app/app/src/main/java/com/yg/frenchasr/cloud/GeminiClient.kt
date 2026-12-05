package com.yg.frenchasr.cloud

import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.Gemini
import com.yg.frenchasr.core.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Gemini REST 调用（纯 HttpURLConnection，不引 okhttp）。
 * 15s 超时；429/5xx/网络错误自动重试 1 次。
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
        history: List<String>
    ): Result = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()
        if (key.isBlank()) {
            return@withContext Result(ok = false, error = "未填写 Gemini API Key", model = settings.geminiModel, target = settings.targetLang)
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
                    Gemini.requestBody(text, settings.targetLang, settings.prompt, history),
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
                    target = settings.targetLang,
                    status = status
                )
            }
            lastErr = "HTTP $status: " + body.take(180)
            if (!Gemini.retryable(status)) break
            if (attempt < 2) Thread.sleep(1200)
        }
        Result(ok = false, error = lastErr, ms = System.currentTimeMillis() - t0, model = settings.geminiModel, target = settings.targetLang)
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

    private fun postJson(url: String, key: String, body: String, proxyUrl: String): Pair<Int, String> {
        val conn = open(url, proxyUrl)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        if (key.isNotBlank()) conn.setRequestProperty("x-goog-api-key", key)
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use(BufferedReader::readText) ?: ""
        conn.disconnect()
        return code to text
    }

    private fun open(url: String, proxyUrl: String): HttpURLConnection {
        val u = URL(url)
        if (proxyUrl.isBlank()) return u.openConnection() as HttpURLConnection
        val normalized = if (proxyUrl.contains("://")) proxyUrl else "http://$proxyUrl"
        val uri = runCatching { java.net.URI(normalized) }.getOrNull()
        val host = uri?.host ?: normalized.substringAfter("://").substringBefore(":").substringBefore("/")
        val uriPort = uri?.port ?: -1
        val port = if (uriPort > 0) uriPort else 8080
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
        return u.openConnection(proxy) as HttpURLConnection
    }

    /** 从 generateContent 响应里取 candidates[0].content.parts[0].text */
    fun extractText(body: String): String {
        val root = runCatching { MiniJson.parse(body) }.getOrNull()
        MiniJson.path(root, "candidates", "0", "content", "parts", "0", "text")?.let { return it }
        MiniJson.path(root, "error", "message")?.let { return it }
        return body.take(400)
    }
}

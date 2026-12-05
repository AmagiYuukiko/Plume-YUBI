package com.yg.frenchasr.cloud

import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.FreeTranslateParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * 免 Key 的翻译通道（Google 网页端点 / MyMemory）。
 * 复用 [GeminiClient.Result] / [GeminiClient.Probe] 作为返回结构，界面层不用区分引擎。
 * 这两家只给译文，不纠错，所以 correctedSource 恒为空串。
 */
class FreeTranslate {

    suspend fun translate(text: String, settings: AsrSettings): GeminiClient.Result =
        withContext(Dispatchers.IO) {
            val engine = FreeTranslateParse.normalize(settings.translateEngine)
            val t0 = System.currentTimeMillis()
            var attempt = 0
            var lastErr = ""
            while (attempt < 2) {
                attempt++
                val r = runCatching { call(engine, text, settings) }
                val (status, body) = r.getOrElse { -1 to (it.message ?: "网络错误") }
                if (status in 200..299) {
                    val parsed = when (engine) {
                        FreeTranslateParse.GOOGLE -> FreeTranslateParse.parseGoogle(body)?.let { it to null }
                            ?: (null to "无法解析 Google 翻译响应")
                        else -> FreeTranslateParse.parseMyMemory(body)
                    }
                    val (translated, err) = parsed
                    if (translated != null) {
                        return@withContext GeminiClient.Result(
                            ok = true,
                            correctedSource = "",
                            translation = translated,
                            ms = System.currentTimeMillis() - t0,
                            model = FreeTranslateParse.label(engine),
                            target = settings.targetLang,
                            status = status
                        )
                    }
                    lastErr = err ?: "空译文"
                    if (!FreeTranslateParse.needsKey(engine) && status in 200..299) break
                } else {
                    lastErr = "HTTP $status: " + body.take(180)
                    if (status !in listOf(408, 429, 500, 502, 503, 504, -1)) break
                }
                if (attempt < 2) Thread.sleep(1200)
            }
            GeminiClient.Result(
                ok = false,
                error = lastErr.ifBlank { "翻译失败" },
                ms = System.currentTimeMillis() - t0,
                model = FreeTranslateParse.label(engine),
                target = settings.targetLang
            )
        }

    /** 连通性探测：用一个短词跑一次真实翻译 */
    suspend fun probe(settings: AsrSettings): GeminiClient.Probe = withContext(Dispatchers.IO) {
        val engine = FreeTranslateParse.normalize(settings.translateEngine)
        val proxyDesc = if (settings.proxyUrl.isBlank()) "系统/直连" else settings.proxyUrl
        val t0 = System.currentTimeMillis()
        val r = runCatching { call(engine, "Bonjour", settings) }
        val ms = System.currentTimeMillis() - t0
        if (r.isFailure) {
            val m = r.exceptionOrNull()?.message ?: "未知错误"
            return@withContext GeminiClient.Probe(
                ok = false, reachable = false, status = -1, ms = ms,
                message = "无法连接：" + m, proxy = proxyDesc
            )
        }
        val (status, body) = r.getOrNull()!!
        val sample = if (engine == FreeTranslateParse.GOOGLE)
            FreeTranslateParse.parseGoogle(body).orEmpty()
        else
            FreeTranslateParse.parseMyMemory(body).first.orEmpty()
        val reachable = status in 200..299 || status in listOf(400, 403, 429)
        val msg = when {
            sample.isNotBlank() -> "连接正常（Bonjour → $sample）"
            status in 200..299 -> "可达但没解析出译文：HTTP $status"
            status == 429 -> "网络可达，已触发免费配额（HTTP 429）"
            status == 403 -> "网络可达但被拒（HTTP 403）"
            else -> "HTTP $status"
        }
        GeminiClient.Probe(
            ok = sample.isNotBlank(), reachable = reachable, status = status, ms = ms,
            message = msg, proxy = proxyDesc, sample = sample.take(60)
        )
    }

    private fun call(engine: String, text: String, settings: AsrSettings): Pair<Int, String> {
        val url = if (engine == FreeTranslateParse.GOOGLE)
            FreeTranslateParse.googleUrl(text, settings.targetLang)
        else
            FreeTranslateParse.myMemoryUrl(text, settings.language, settings.targetLang)
        return get(url, settings.proxyUrl)
    }

    private fun get(url: String, proxyUrl: String): Pair<Int, String> {
        val conn = open(url, proxyUrl)
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) FrenchAsrWorkbench/1.0")
        conn.setRequestProperty("Accept", "application/json, text/plain, */*")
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
}

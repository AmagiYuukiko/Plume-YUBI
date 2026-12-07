package com.yg.frenchasr.cloud

import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.FreeTranslateParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 免 Key 的翻译通道（Google 网页端点 / MyMemory）。
 * 复用 [GeminiClient.Result] / [GeminiClient.Probe] 作为返回结构，界面层不用区分引擎。
 * 这两家只给译文，不纠错，所以 correctedSource 恒为空串。连接与代理构建走 [HttpClient]。
 */
class FreeTranslate {

    /** 这两家都按浏览器请求才给 JSON，头固定，不必每个调用点重复 */
    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) FrenchAsrWorkbench/1.0",
        "Accept" to "application/json, text/plain, */*"
    )

    suspend fun translate(
        text: String,
        settings: AsrSettings,
        sourceLangOverride: String? = null,
        targetLangOverride: String? = null
    ): GeminiClient.Result =
        withContext(Dispatchers.IO) {
            val engine = FreeTranslateParse.normalize(settings.translateEngine)
            val source = sourceLangOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.language
            val target = targetLangOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.targetLang
            val t0 = System.currentTimeMillis()
            var attempt = 0
            var lastErr = ""
            while (attempt < 2) {
                attempt++
                val r = runCatching { call(engine, text, settings, source, target) }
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
                            target = target,
                            status = status
                        )
                    }
                    lastErr = err ?: "空译文"
                    if (!FreeTranslateParse.needsKey(engine) && status in 200..299) break
                } else {
                    lastErr = "HTTP $status: " + body.take(180)
                    if (status !in listOf(408, 429, 500, 502, 503, 504, -1)) break
                }
                if (attempt < 2) delay(GeminiClient.RETRY_DELAY_MS)
            }
            GeminiClient.Result(
                ok = false,
                error = lastErr.ifBlank { "翻译失败" },
                ms = System.currentTimeMillis() - t0,
                model = FreeTranslateParse.label(engine),
                target = target
            )
        }

    /** 连通性探测：用一个短词跑一次真实翻译 */
    suspend fun probe(settings: AsrSettings): GeminiClient.Probe = withContext(Dispatchers.IO) {
        val engine = FreeTranslateParse.normalize(settings.translateEngine)
        val proxyDesc = if (settings.proxyUrl.isBlank()) "系统/直连" else settings.proxyUrl
        val t0 = System.currentTimeMillis()
        // 探测词固定是法语，不能沿用 settings.language：单语锁成 zh 时会把 sl=zh-CN 传过去，
        // 拿法语词去当中文探测，端点要么直译成拼音要么报错。原文恒为 fr；
        // 目标若也是 fr 就改探 fr→zh，避免原地翻译拿不到有意义的样本。
        val probeTarget = settings.targetLang.trim().let {
            if (it.isEmpty() || it.equals("fr", true)) "zh" else it
        }
        val r = runCatching { call(engine, "Bonjour", settings, sourceLang = "fr", targetLang = probeTarget) }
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

    private fun call(
        engine: String,
        text: String,
        settings: AsrSettings,
        sourceLang: String = settings.language,
        targetLang: String = settings.targetLang
    ): Pair<Int, String> {
        val url = if (engine == FreeTranslateParse.GOOGLE)
            FreeTranslateParse.googleUrl(text, targetLang, sourceLang)
        else
            FreeTranslateParse.myMemoryUrl(text, sourceLang, targetLang)
        return get(url, settings.proxyUrl)
    }

    private fun get(url: String, proxyUrl: String): Pair<Int, String> =
        HttpClient.get(url = url, proxyUrl = proxyUrl, headers = headers)
}

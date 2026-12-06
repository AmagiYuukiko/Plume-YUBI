package com.yg.frenchasr.cloud

import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL

/**
 * 云端 HTTP 公共层：代理地址解析 + 连接构建 + 简单 GET / POST。
 *
 * 原先 `GeminiClient` 与 `FreeTranslate` 各有一份一模一样的 `open(url, proxyUrl)`，
 * 改一次超时或代理规则要改两处，容易漏。这里收成一份：
 *  - [parseProxy] 是纯函数（只吃字符串、只吐 host/port），JVM 单测里可以逐条断言；
 *  - [open] / [get] / [postJson] 只碰 `java.net`，不引 okhttp，APK 体积不变。
 */
object HttpClient {

    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 15_000

    /** 用户只写了主机名（常见于 Clash / v2rayN 之外的本地代理）时的兜底端口 */
    const val DEFAULT_PROXY_PORT = 8080

    /** 解析结果：HTTP 代理的主机与端口 */
    data class ProxySpec(val host: String, val port: Int) {
        override fun toString(): String = "$host:$port"
    }

    /**
     * 解析用户填写的代理串，返回 null 表示「直连 / 走系统默认路由」。
     *
     * 支持的写法：
     *  - `127.0.0.1:7890`（最常见，用户可以省略 scheme）
     *  - `http://127.0.0.1:7890`、`socks5://192.168.1.2:1080`（scheme 只用于切出 host，连接统一按 HTTP 代理）
     *  - `proxy.example.com`（没写端口 → [DEFAULT_PROXY_PORT]）
     *  - `http://user:pass@host:8080`（忽略 userinfo，本工程不需要代理认证）
     *
     * 解析不出主机名时返回 null（等同直连）——宁可直连，也不要因为一个畸形代理串把整次请求炸掉。
     */
    fun parseProxy(proxyUrl: String?): ProxySpec? {
        val raw = proxyUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val normalized = if (raw.contains("://")) raw else "http://$raw"
        val uri = runCatching { URI(normalized) }.getOrNull()
        val host = uri?.host?.takeIf { it.isNotBlank() }
            ?: normalized.substringAfter("://", "")
                .substringBefore("/")
                .substringBefore(":")
                .takeIf { it.isNotBlank() }
            ?: return null
        val port = uri?.port?.takeIf { it in 1..65535 } ?: DEFAULT_PROXY_PORT
        return ProxySpec(host, port)
    }

    /** ProxySpec → java.net.Proxy；null 表示直连 */
    fun toProxy(spec: ProxySpec?): Proxy? =
        spec?.let { Proxy(Proxy.Type.HTTP, InetSocketAddress(it.host, it.port)) }

    /** 建连接：proxyUrl 为空就交给系统默认路由 */
    fun open(url: String, proxyUrl: String?): HttpURLConnection {
        val u = URL(url)
        val proxy = toProxy(parseProxy(proxyUrl)) ?: return u.openConnection() as HttpURLConnection
        return u.openConnection(proxy) as HttpURLConnection
    }

    /**
     * POST 一段 JSON，返回 HTTP 状态码 + 响应体（2xx 读 inputStream，其余读 errorStream）。
     * 不在这里判成功与否：调用方按状态码决定重试 / 报错文案。
     */
    fun postJson(
        url: String,
        body: String,
        proxyUrl: String?,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): Pair<Int, String> {
        val conn = open(url, proxyUrl)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            applyHeaders(conn, headers)
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode to readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    /** GET，返回 HTTP 状态码 + 响应体（同 [postJson]） */
    fun get(
        url: String,
        proxyUrl: String?,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): Pair<Int, String> {
        val conn = open(url, proxyUrl)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            applyHeaders(conn, headers)
            return conn.responseCode to readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun applyHeaders(conn: HttpURLConnection, headers: Map<String, String>) {
        for ((k, v) in headers) {
            if (v.isNotBlank()) conn.setRequestProperty(k, v)
        }
    }

    /** 2xx 读 inputStream，其余读 errorStream；空体返回空串 */
    private fun readBody(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use(BufferedReader::readText) ?: ""
    }
}

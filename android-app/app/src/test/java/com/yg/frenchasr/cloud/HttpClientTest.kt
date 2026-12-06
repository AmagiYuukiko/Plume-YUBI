package com.yg.frenchasr.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 代理串解析（纯逻辑，不联网）。
 * 这些写法都是用户真填过的：`127.0.0.1:7890`、带 scheme 的、只写主机名的、以及手滑写坏的。
 */
class HttpClientTest {

    @Test
    fun blankProxyMeansDirect() {
        assertNull(HttpClient.parseProxy(null))
        assertNull(HttpClient.parseProxy(""))
        assertNull(HttpClient.parseProxy("   "))
    }

    @Test
    fun bareHostPortIsAccepted() {
        val p = HttpClient.parseProxy("127.0.0.1:7890")!!
        assertEquals("127.0.0.1", p.host)
        assertEquals(7890, p.port)
        assertEquals("127.0.0.1:7890", p.toString())
    }

    @Test
    fun httpSchemeIsStrippedForConnection() {
        val p = HttpClient.parseProxy("http://127.0.0.1:7890")!!
        assertEquals("127.0.0.1", p.host)
        assertEquals(7890, p.port)
    }

    @Test
    fun missingPortFallsBackToDefault() {
        val p = HttpClient.parseProxy("http://proxy.local")!!
        assertEquals("proxy.local", p.host)
        assertEquals(HttpClient.DEFAULT_PROXY_PORT, p.port)
        assertEquals(HttpClient.DEFAULT_PROXY_PORT, HttpClient.parseProxy("proxy.local")!!.port)
    }

    @Test
    fun schemeOtherThanHttpStillYieldsHostPort() {
        val p = HttpClient.parseProxy("socks5://192.168.1.2:1080")!!
        assertEquals("192.168.1.2", p.host)
        assertEquals(1080, p.port)
    }

    @Test
    fun userInfoIsIgnored() {
        val p = HttpClient.parseProxy("http://user:pass@10.0.0.2:8081")!!
        assertEquals("10.0.0.2", p.host)
        assertEquals(8081, p.port)
    }

    @Test
    fun trailingSlashAndSpacesAreTolerated() {
        val p = HttpClient.parseProxy("  192.168.1.9:8888/  ")!!
        assertEquals("192.168.1.9", p.host)
        assertEquals(8888, p.port)
    }

    @Test
    fun garbageFallsBackToDirectInsteadOfCrashing() {
        // 解析不出主机名时返回 null（= 直连），绝不让一个畸形代理串把整次请求炸掉
        assertNull(HttpClient.parseProxy("::::"))
        assertNull(HttpClient.parseProxy("http://"))
    }

    @Test
    fun proxyObjectUsesHttpTypeAndResolvedAddress() {
        val proxy = HttpClient.toProxy(HttpClient.parseProxy("127.0.0.1:7890"))!!
        assertEquals(java.net.Proxy.Type.HTTP, proxy.type())
        val addr = proxy.address() as java.net.InetSocketAddress
        assertEquals(7890, addr.port)
        assertTrue(addr.hostString.isNotBlank())
        assertNull(HttpClient.toProxy(null))
    }
}

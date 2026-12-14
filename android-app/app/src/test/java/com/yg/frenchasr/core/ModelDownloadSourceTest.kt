package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 多源下载 + SHA-256 校验的纯 JVM 测试（不碰 Android）。
 *
 * 关注三件事：
 *  1. 候选源顺序与去重（自定义镜像 → GitHub → gh-proxy → ModelScope）；
 *  2. SHA-256 算得对（NIST 官方向量）且「没登记哈希就不拦人」；
 *  3. 哪些 HTTP 状态码值得换镜像重试。
 */
class ModelDownloadSourceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // SHA-256 标准测试向量（NIST / RFC 6234 附录）
    private val sha256Empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val sha256Abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    // ------------------------------------------------------------------ 文件名

    @Test
    fun archiveNameUsesFirstDirName() {
        assertEquals("sherpa-onnx-whisper-turbo.tar.bz2", ModelDownloadSource.archiveFileName(ModelSpecs.WHISPER))
        assertEquals(
            "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8.tar.bz2",
            ModelDownloadSource.archiveFileName(ModelSpecs.CANARY)
        )
        assertEquals("sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01.tar.bz2",
            ModelDownloadSource.archiveFileName(ModelSpecs.COHERE))
    }

    @Test
    fun archiveNameStripsTrailingSlash() {
        // 目录名历史上出现过带结尾 / 的写法，不能拼出 double slash + .tar.bz2
        val spec = ModelSpecs.CANARY.copy(dirNames = listOf("foo-bar/", "baz"))
        assertEquals("foo-bar.tar.bz2", ModelDownloadSource.archiveFileName(spec))
    }

    // ------------------------------------------------------------------ 候选源

    @Test
    fun candidatesAreOrderedAndComplete() {
        val list = ModelDownloadSource.candidatesFor(ModelSpecs.CANARY)
        assertEquals(3, list.size)
        // 国内默认优先 ModelScope 魔搭镜像，再回退加速镜像与 GitHub
        assertEquals(listOf("ModelScope 镜像", "国内加速镜像", "GitHub 直连"), list.map { it.name })

        val file = ModelDownloadSource.archiveFileName(ModelSpecs.CANARY)
        assertEquals(MODELSCOPE_BASE + file, list[0].url)
        assertEquals(GHPROXY_MIRROR_BASE + file, list[1].url)
        assertEquals(GITHUB_BASE + file, list[2].url)
        assertTrue(list[0].url.startsWith("https://modelscope.cn/"))
        assertTrue(list[1].url.startsWith("https://gh-proxy.com/https://github.com/"))
        assertTrue(list[2].url.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"))

        val overseas = ModelDownloadSource.candidatesFor(ModelSpecs.CANARY, preferDomestic = false)
        assertEquals(listOf("GitHub 直连", "国内加速镜像", "ModelScope 镜像"), overseas.map { it.name })
    }

    @Test
    fun customMirrorComesFirstAndGetsTrailingSlash() {
        val file = ModelDownloadSource.archiveFileName(ModelSpecs.QWEN)
        val noSlash = ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "https://mirror.example.com/models")
        assertEquals(4, noSlash.size)
        assertEquals("自定义镜像", noSlash[0].name)
        assertEquals("https://mirror.example.com/models/$file", noSlash[0].url)

        // 结尾已经带 / 的写法必须与不带的结果一模一样（不能出现 //）
        val withSlash = ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "https://mirror.example.com/models/")
        assertEquals(noSlash.map { it.url }, withSlash.map { it.url })

        // 前后空白也无所谓
        val padded = ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "  https://mirror.example.com/models  ")
        assertEquals(noSlash[0].url, padded[0].url)
    }

    @Test
    fun blankOrNullCustomMirrorIsIgnored() {
        assertEquals(3, ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, null).size)
        assertEquals(3, ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "").size)
        assertEquals(3, ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "   ").size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun customMirrorMustBeHttpsExceptLocalhost() {
        ModelDownloadSource.candidatesFor(ModelSpecs.QWEN, "http://mirror.example.com/models")
    }

    @Test
    fun candidatesAreDeduplicatedByUrl() {
        // 自定义镜像填成 GitHub 官方地址时，同一个 URL 只留一条（保留先出现的名字）
        val list = ModelDownloadSource.candidatesFor(ModelSpecs.WHISPER, GITHUB_BASE)
        assertEquals(3, list.size)
        assertEquals("自定义镜像", list[0].name)
        assertEquals(list.map { it.url }.toSet().size, list.size)
    }

    // ------------------------------------------------------------------ SHA-256

    @Test
    fun sha256MatchesKnownVectorsForBytes() {
        assertEquals(sha256Empty, ModelDownloadSource.sha256Hex(ByteArray(0)))
        assertEquals(sha256Abc, ModelDownloadSource.sha256Hex("abc".toByteArray()))
        // 大小写与长度：固定 64 位小写 hex
        val hex = ModelDownloadSource.sha256Hex("abc".toByteArray())
        assertEquals(64, hex.length)
        assertTrue(hex.all { it in "0123456789abcdef" })
    }

    @Test
    fun sha256FileMatchesBytesAcrossBufferBoundary() {
        // 200 KB：跨越 64 KB 读缓冲区，验证流式读取不会漏字节
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val f = tmp.newFile("archive.bin")
        f.writeBytes(bytes)
        assertEquals(sha256Empty.length, ModelDownloadSource.sha256Hex(f).length)
        assertEquals(ModelDownloadSource.sha256Hex(bytes), ModelDownloadSource.sha256Hex(f))

        val empty = tmp.newFile("empty.bin")
        assertEquals(sha256Empty, ModelDownloadSource.sha256Hex(empty))
    }

    @Test
    fun verifyPassesIncludingDifferentCase() {
        val f = tmp.newFile("abc.txt")
        f.writeText("abc")
        assertEquals(true to sha256Abc, ModelDownloadSource.verifySha256(f, sha256Abc))
        assertEquals(true, ModelDownloadSource.verifySha256(f, sha256Abc.uppercase()).first)
        assertEquals(true, ModelDownloadSource.verifySha256(f, "  $sha256Abc  ").first)
    }

    @Test
    fun verifyFailsOnMismatchAndReportsActual() {
        val f = tmp.newFile("abc2.txt")
        f.writeText("abc")
        val (ok, actual) = ModelDownloadSource.verifySha256(f, "0".repeat(64))
        assertFalse(ok)
        assertEquals(sha256Abc, actual)
        // 期望值是空白 / null 时跳过校验，绝不能因为「没登记」就判失败
        assertTrue(ModelDownloadSource.verifySha256(f, null).first)
        assertTrue(ModelDownloadSource.verifySha256(f, "").first)
        assertTrue(ModelDownloadSource.verifySha256(f, "   ").first)
        assertEquals(true to "", ModelDownloadSource.verifySha256(f, null))
    }

    @Test
    fun expectedSha256UsesOverridesAndNormalizes() {
        // 清单默认留空：不校验（不要为了测试编造真实模型的哈希）
        assertTrue(ModelDownloadSource.EXPECTED_SHA256.values.all { it.length == 64 })

        assertNull(ModelDownloadSource.expectedSha256("no-such-model-for-test"))
        val validHex = "a".repeat(64)
        assertEquals(validHex, ModelDownloadSource.expectedSha256("m1", mapOf("m1" to "  ${validHex.uppercase()}  ")))
        // 空白覆盖 = 显式关闭校验
        assertNull(ModelDownloadSource.expectedSha256("m1", mapOf("m1" to "   ")))
        assertEquals(ModelDownloadSource.EXPECTED_SHA256["qwen3-asr"],
            ModelDownloadSource.expectedSha256("qwen3-asr", mapOf("qwen3-asr" to "   ")))
        // 没登记哈希时，download 的校验环节会直接放行
        assertTrue(
            ModelDownloadSource.verifySha256(
                tmp.newFile("no-hash.bin").apply { writeText("x") },
                ModelDownloadSource.expectedSha256("no-such-model-for-test")
            ).first
        )
    }

    // ------------------------------------------------------------------ 重试判定

    @Test
    fun retryableStatusCodes() {
        for (code in listOf(403, 404, 408, 429, 500, 502, 503, 504, 599)) {
            assertTrue("$code 应该换下一个镜像重试", ModelDownloadSource.isRetryableHttpStatus(code))
        }
        for (code in listOf(200, 206, 304, 400, 401, 416, 451)) {
            assertFalse("$code 不该当作可重试", ModelDownloadSource.isRetryableHttpStatus(code))
        }
    }
}

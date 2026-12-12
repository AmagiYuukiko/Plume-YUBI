package com.yg.frenchasr.core

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * 模型下载源清单（纯 Kotlin，无 Android 依赖，可直接单测）。
 *
 * 背景：`huggingface` / GitHub Release 在国内经常被墙或被限速，而 `.tar.bz2` 又动辄 150 MB–1.6 GB。
 * 所以下载器不再只认一个地址：先给用户自定义镜像（自己在路由器 / NAS / 内网机上挂一份），
 * 再依次试 GitHub 直连、gh-proxy 加速、ModelScope 镜像。谁先连通就用谁，中途失败自动换下一个。
 *
 * 另一个问题是「下到一半断了」和「下到的包其实是坏的」：
 *  - 断点续传靠 `.part` + HTTP Range，见 `cloud/ModelManager.kt`；
 *  - 完整性靠 SHA-256，清单在 [EXPECTED_SHA256]，**没登记哈希就不校验**（宁可放过，不能拿假哈希把人坑死）。
 */

/** 一个候选下载源：`name` 是给人看的（会出现在下载进度文案里），`url` 是完整压缩包地址。 */
data class MirrorCandidate(val name: String, val url: String)

/** GitHub Releases 官方直连（也是默认首选）。 */
const val GITHUB_BASE: String = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"

/** 国内 GitHub 加速代理（把完整 GitHub 地址拼在自己后面）。 */
const val GHPROXY_MIRROR_BASE: String =
    "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"

/** ModelScope 上的同一批模型（k2-fsa 官方镜像仓库）。 */
const val MODELSCOPE_BASE: String =
    "https://modelscope.cn/models/k2-fsa/sherpa-onnx-asr-models/resolve/master/"

object ModelDownloadSource {

    /**
     * SHA-256 清单：`ModelSpec.id` → 64 位小写 hex。
     *
     * 默认留空 = 不校验（下载照常进行）。只有当某个模型真的算出并核对过官方包哈希之后，
     * 才把 `"canary-180m" to "<64 位 hex>"` 这类条目加进来；加了就自动参与校验。
     * **绝对不要为了让测试「看起来在跑」而编造哈希**——那会让所有用户下载失败。
     */
    val EXPECTED_SHA256: Map<String, String> = emptyMap()

    /** 压缩包文件名：取模型第一个目录名（去掉结尾 `/`）加 `.tar.bz2`。 */
    fun archiveFileName(spec: ModelSpec): String =
        spec.dirNames.first().removeSuffix("/") + ".tar.bz2"

    /**
     * 候选下载源，按优先级排序且去重（按 URL 归一化后比较）：
     * 国内默认优先高速直连，避免国内用户在 GitHub 直连上白等 20 秒超时：
     * 1. 自定义镜像（仅在 [customMirrorBase] 非空白时；自动补结尾 `/`）
     * 2. ModelScope 魔搭社区镜像（国内高速直连）
     * 3. 国内加速镜像（gh-proxy）
     * 4. GitHub 官方直连（海外或备用兜底）
     */
    fun candidatesFor(
        spec: ModelSpec,
        customMirrorBase: String? = null,
        preferDomestic: Boolean = true
    ): List<MirrorCandidate> {
        val file = archiveFileName(spec)
        // LinkedHashMap 保序 + 去重：同一个 URL 只留第一次出现的那个名字
        val ordered = LinkedHashMap<String, MirrorCandidate>()

        fun add(name: String, base: String) {
            val url = base + file
            val key = url.lowercase(Locale.US)
            if (!ordered.containsKey(key)) ordered[key] = MirrorCandidate(name, url)
        }

        val custom = customMirrorBase?.trim()
        if (!custom.isNullOrBlank()) add("自定义镜像", normalizeBase(custom))
        if (preferDomestic) {
            add("ModelScope 镜像", MODELSCOPE_BASE)
            add("国内加速镜像", GHPROXY_MIRROR_BASE)
            add("GitHub 直连", GITHUB_BASE)
        } else {
            add("GitHub 直连", GITHUB_BASE)
            add("国内加速镜像", GHPROXY_MIRROR_BASE)
            add("ModelScope 镜像", MODELSCOPE_BASE)
        }
        return ordered.values.toList()
    }

    /**
     * 该模型应校验的 SHA-256：`overrides` 优先于 [EXPECTED_SHA256]；空白（或没登记）返回 null。
     * 返回值已 trim + 转小写。
     */
    fun expectedSha256(specId: String, overrides: Map<String, String> = emptyMap()): String? {
        val raw = overrides[specId] ?: EXPECTED_SHA256[specId] ?: return null
        val normalized = raw.trim().lowercase(Locale.US)
        return normalized.ifBlank { null }
    }

    /** 流式算文件 SHA-256（64 KB 缓冲区，1.6 GB 的包也不会把内存吃爆），返回 64 位小写 hex。 */
    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    /** 内存里已有字节的 SHA-256（单测与小文件用）。 */
    fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * 校验文件 SHA-256。
     *
     * - [expectedHex] 为 null / 空白：跳过校验，返回 `true to ""`（没有清单就别拦人）；
     * - 否则计算实际值，与期望值**忽略大小写**比较，返回 `(是否一致) to 实际 hex`。
     */
    fun verifySha256(file: File, expectedHex: String?): Pair<Boolean, String> {
        if (expectedHex.isNullOrBlank()) return true to ""
        val actual = sha256Hex(file)
        val expected = expectedHex.trim()
        return actual.equals(expected, ignoreCase = true) to actual
    }

    /** 这些 HTTP 状态码值得换一个镜像再试（404/403 常见于镜像没同步，5xx/408/429 是对方临时抽风）。 */
    fun isRetryableHttpStatus(code: Int): Boolean =
        code == 404 || code == 403 || code == 408 || code == 429 || code >= 500

    // ---- 内部工具 ----

    /** 自定义镜像根地址归一化：去空白，保证结尾一个 `/`。 */
    private fun normalizeBase(base: String): String {
        val trimmed = base.trim()
        if (trimmed.isEmpty()) return trimmed
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    private fun toHex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return sb.toString()
    }
}

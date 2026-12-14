package com.yg.frenchasr.core

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.net.URI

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
     * SHA-256 清单：`ModelSpec.id` / 说话人分离资产键 → 64 位小写 hex。
     *
     * 全部条目均取自 `k2-fsa/sherpa-onnx` GitHub Releases 官方 API 摘要或完整落盘实测字节校验；
     * 未提供上游摘要的旧资产（`whisper-turbo`、`zipformer-stream`）保持留空跳过校验，绝不编造哈希。
     */
    val EXPECTED_SHA256: Map<String, String> = mapOf(
        // GitHub Releases asr-models 官方 digest（2026-12-13 核验）
        "cohere-2b" to "bd582588d50685a795dcd2807ab77e11361b8312d96c53884682def45ab4206d",
        "canary-180m" to "7a38ed8b13f014ad632b09ff8d22e0c6f1359dd046af9235d281dfae841b9ab9",
        "qwen3-asr" to "393f8a14e2f5fb96746aaab342997a40641001fbd5bf9592a080a8329178ee96",
        // 说话人分离两件套（speaker-segmentation-models 完整落盘 6,958,444 B 实测 + speaker-recongition-models 官方 digest）
        "diarization-seg" to "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488",
        "diarization-emb" to "f1ee61be04000b50392a63442e5dd9feaea7e81dddd494d3647cf1c3d88a1498"
    )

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
        if (!custom.isNullOrBlank()) {
            require(isAllowedCustomMirror(custom)) { "自定义镜像必须使用 HTTPS（仅允许 localhost 调试地址使用 HTTP）" }
            add("自定义镜像", normalizeBase(custom))
        }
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
        val override = overrides[specId]?.trim()
        val raw = if (!override.isNullOrBlank()) override else EXPECTED_SHA256[specId] ?: return null
        val normalized = raw.trim().lowercase(Locale.US)
        return normalized.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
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

    fun isAllowedCustomMirror(base: String): Boolean {
        val uri = runCatching { URI(base.trim()) }.getOrNull() ?: return false
        if (uri.scheme.equals("https", ignoreCase = true)) return true
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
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

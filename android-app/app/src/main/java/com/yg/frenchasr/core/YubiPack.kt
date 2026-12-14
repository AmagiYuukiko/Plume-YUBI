package com.yg.frenchasr.core

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/**
 * `.yubipack` 离线模型包与通用归档（`.zip` / `.tar.bz2`）解析、校验与安全解压引擎（纯 Kotlin，可直接 JVM 单测）。
 *
 * 设计亮点（针对国内网盘与微信/QQ 传输场景）：
 *  1. 魔数探测而非死盯扩展名：微信经常把 `.yubipack` 重命名成 `.yubipack.1`，通过文件头 `PK\x03\x04` / `BZh` 仍可识别。
 *  2. 单次流式解压同时计算 SHA-256：1.6 GB 大包无需二遍读盘，落盘前即可发现坏包并拦截。
 *  3. 先解到临时目录，校验全部通过后再按模型子目录原子覆盖：导入中断或坏包绝不破坏已有模型；
 *     导入 `onnx/opus-*` 时不会误删用户自己放的 `onnx/nllb-600m`。
 *  4. 严格 ZipSlip 防护：拒绝任何包含 `..`、绝对路径或反斜杠越界的条目。
 */
object YubiPack {

    const val MANIFEST_NAME: String = "yubipack.json"
    /** 防 Zip 炸弹硬上限：单个离线模型包解压总量不超过 10 GB */
    const val MAX_EXTRACT_BYTES: Long = 10L * 1024L * 1024L * 1024L
    const val MAX_EXTRACT_FILES: Int = 5000
    const val MAX_SINGLE_FILE_BYTES: Long = 2L * 1024L * 1024L * 1024L
    const val MAX_COMPRESSION_RATIO: Long = 1000L

    enum class ArchiveKind { YUBIPACK_ZIP, RAW_ZIP, TAR_BZ2, UNKNOWN }

    data class PackEntry(
        val kind: String,        // "asr" | "mt"
        val id: String,          // e.g. "qwen3-asr" | "local-opus"
        val label: String,
        val rootDir: String,     // e.g. "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25" | "onnx"
        val unpackedMb: Int,
        val ramMb: Int,
        val license: String = "",
        val fileCount: Int = 0
    )

    data class Manifest(
        val formatVersion: Int,
        val packId: String,
        val packName: String,
        val tier: String,
        val minRamGb: Int,
        val recommendedRamGb: Int,
        val commercialSafe: Boolean,
        val createdAt: String,
        val description: String,
        val entries: List<PackEntry>,
        val checksums: Map<String, String>
    )

    data class Inspection(
        val ok: Boolean,
        val archiveKind: ArchiveKind,
        val packName: String,
        val description: String,
        val minRamGb: Int,
        val requiredStorageMb: Long,
        val entries: List<PackEntry>,
        val manifest: Manifest?,
        val error: String? = null
    )

    data class ImportResult(
        val ok: Boolean,
        val packName: String,
        val importedAsrIds: List<String>,
        val importedMtIds: List<String>,
        val extractedFiles: Int,
        val extractedBytes: Long,
        val message: String
    )

    /** 校验归档相对路径安全（防 ZipSlip 路径穿越） */
    fun isSafeRelativePath(rawPath: String): Boolean {
        if (rawPath.isBlank()) return false
        val p = rawPath.replace('\\', '/')
        if (p.startsWith("/") || p.startsWith("~") || p.contains(":")) return false
        val parts = p.trimEnd('/').split('/')
        return parts.none { it == ".." || it == "." || it.isBlank() }
    }

    /** 按文件头魔数探测归档类型（兼容微信把扩展名改成 `.yubipack.1` 的情况） */
    fun detectArchiveKind(file: File): ArchiveKind {
        if (!file.isFile || file.length() < 4) return ArchiveKind.UNKNOWN
        val head = ByteArray(4)
        FileInputStream(file).use { ins ->
            if (ins.read(head) < 3) return ArchiveKind.UNKNOWN
        }
        // ZIP: PK\x03\x04 or PK\x05\x06
        if (head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            (head[2] == 0x03.toByte() || head[2] == 0x05.toByte())
        ) {
            val hasManifest = runCatching {
                ZipFile(file).use { zf -> zf.getEntry(MANIFEST_NAME) != null }
            }.getOrDefault(false)
            return if (hasManifest) ArchiveKind.YUBIPACK_ZIP else ArchiveKind.RAW_ZIP
        }
        // BZip2: "BZh"
        if (head[0] == 'B'.code.toByte() && head[1] == 'Z'.code.toByte() && head[2] == 'h'.code.toByte()) {
            return ArchiveKind.TAR_BZ2
        }
        return ArchiveKind.UNKNOWN
    }

    /** 解析 yubipack.json 内容 */
    fun parseManifest(json: String): Manifest {
        val root = MiniJson.parse(json) as? Map<*, *>
            ?: throw IllegalArgumentException("yubipack.json 不是合法的 JSON 对象")
        fun str(m: Map<*, *>, k: String, def: String = ""): String =
            MiniJson.str(m[k])?.trim() ?: def
        fun intVal(m: Map<*, *>, k: String, def: Int = 0): Int =
            (m[k] as? Double)?.toInt() ?: MiniJson.str(m[k])?.toIntOrNull() ?: def
        fun boolVal(m: Map<*, *>, k: String, def: Boolean = true): Boolean =
            (m[k] as? Boolean) ?: def

        val formatVersion = intVal(root, "formatVersion", 0)
        if (formatVersion != 1) {
            throw IllegalArgumentException("不支持的离线包版本：formatVersion=$formatVersion（当前支持 v1）")
        }
        val rawEntries = (root["entries"] as? List<*>) ?: emptyList<Any?>()
        val entries = rawEntries.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val rootDir = str(m, "rootDir").trimEnd('/')
            if (rootDir.isEmpty() || !isSafeRelativePath(rootDir)) {
                throw IllegalArgumentException("清单包含非法目录：$rootDir")
            }
            PackEntry(
                kind = str(m, "kind", "asr").lowercase(Locale.US),
                id = str(m, "id"),
                label = str(m, "label").ifBlank { str(m, "id") },
                rootDir = rootDir,
                unpackedMb = intVal(m, "unpackedMb", 0),
                ramMb = intVal(m, "ramMb", 0),
                license = str(m, "license"),
                fileCount = intVal(m, "fileCount", 0)
            )
        }
        if (entries.isEmpty()) {
            throw IllegalArgumentException("yubipack.json 缺少有效的模型条目（entries 为空）")
        }

        val checksums = LinkedHashMap<String, String>()
        val rawChecks = root["checksums"] as? Map<*, *>
        if (rawChecks != null) {
            for ((k, v) in rawChecks) {
                val path = (k as? String)?.replace('\\', '/')?.trimStart('/') ?: continue
                val hex = MiniJson.str(v)?.trim()?.lowercase(Locale.US) ?: continue
                if (!isSafeRelativePath(path)) {
                    throw IllegalArgumentException("校验清单包含非法路径：$path")
                }
                if (hex.length == 64) {
                    checksums[path] = hex
                }
            }
        }

        return Manifest(
            formatVersion = formatVersion,
            packId = str(root, "packId"),
            packName = str(root, "packName").ifBlank { str(root, "packId", "语笔离线模型包") },
            tier = str(root, "tier"),
            minRamGb = intVal(root, "minRamGb", 0),
            recommendedRamGb = intVal(root, "recommendedRamGb", 0),
            commercialSafe = boolVal(root, "commercialSafe", true),
            createdAt = str(root, "createdAt"),
            description = str(root, "description"),
            entries = entries,
            checksums = checksums
        )
    }

    /** 预检离线包（快速只读，不解压大文件），用于在弹窗中向用户展示模型列表与设备适配度 */
    fun inspect(file: File, displayName: String? = null): Inspection {
        val fallbackName = (displayName?.takeIf { it.isNotBlank() } ?: file.name)
        val kind = detectArchiveKind(file)
        if (kind == ArchiveKind.UNKNOWN) {
            return Inspection(
                ok = false,
                archiveKind = kind,
                packName = fallbackName,
                description = "",
                minRamGb = 0,
                requiredStorageMb = 0L,
                entries = emptyList(),
                manifest = null,
                error = "无法识别该文件格式（请导入 .yubipack、.tar.bz2 或 .zip 格式的离线模型包）"
            )
        }

        return try {
            when (kind) {
                ArchiveKind.YUBIPACK_ZIP -> inspectYubiPackZip(file)
                ArchiveKind.RAW_ZIP -> inspectRawZip(file, fallbackName)
                ArchiveKind.TAR_BZ2 -> inspectTarBz2(file, fallbackName)
                ArchiveKind.UNKNOWN -> error("unreachable")
            }
        } catch (t: Throwable) {
            Inspection(
                ok = false,
                archiveKind = kind,
                packName = fallbackName,
                description = "",
                minRamGb = 0,
                requiredStorageMb = 0L,
                entries = emptyList(),
                manifest = null,
                error = t.message ?: "模型包已损坏或格式不受支持"
            )
        }
    }

    private fun inspectYubiPackZip(file: File): Inspection {
        ZipFile(file).use { zf ->
            val manifestEntry = zf.getEntry(MANIFEST_NAME)
                ?: throw IOException("缺少 $MANIFEST_NAME")
            val jsonText = zf.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = parseManifest(jsonText)

            var totalUncompressed = 0L
            val zipEntries = zf.entries()
            var zipEntriesCount = 0
            while (zipEntries.hasMoreElements()) {
                val ze = zipEntries.nextElement()
                if (++zipEntriesCount > MAX_EXTRACT_FILES) throw IOException("安全拦截：文件数量超过上限")
                if (!isSafeRelativePath(ze.name)) {
                    throw IOException("安全拦截：模型包包含越界路径 ${ze.name}")
                }
                if (!ze.isDirectory && ze.size > MAX_SINGLE_FILE_BYTES) throw IOException("安全拦截：单文件超过上限")
                if (!ze.isDirectory && ze.compressedSize > 0 && ze.size > ze.compressedSize * MAX_COMPRESSION_RATIO)
                    throw IOException("安全拦截：压缩比异常，疑似压缩炸弹")
                if (!ze.isDirectory && ze.size > 0) {
                    totalUncompressed += ze.size
                }
                if (totalUncompressed > MAX_EXTRACT_BYTES) throw IOException("安全拦截：解压体积超过上限")
            }
            val manifestMb = manifest.entries.sumOf { it.unpackedMb.toLong() }
            val actualMb = (totalUncompressed / (1024L * 1024L)).coerceAtLeast(1L)
            val needMb = maxOf(manifestMb, actualMb)

            return Inspection(
                ok = true,
                archiveKind = ArchiveKind.YUBIPACK_ZIP,
                packName = manifest.packName,
                description = manifest.description,
                minRamGb = manifest.minRamGb,
                requiredStorageMb = needMb,
                entries = manifest.entries,
                manifest = manifest
            )
        }
    }

    private fun inspectRawZip(file: File, displayName: String): Inspection {
        val paths = ArrayList<String>()
        var totalSize = 0L
        ZipFile(file).use { zf ->
            val en = zf.entries()
            var count = 0
            while (en.hasMoreElements()) {
                val ze = en.nextElement()
                if (++count > MAX_EXTRACT_FILES) throw IOException("安全拦截：文件数量超过上限")
                if (!isSafeRelativePath(ze.name)) {
                    throw IOException("安全拦截：压缩包包含越界路径 ${ze.name}")
                }
                paths += ze.name.replace('\\', '/')
                if (!ze.isDirectory && ze.size > MAX_SINGLE_FILE_BYTES) throw IOException("安全拦截：单文件超过上限")
                if (!ze.isDirectory && ze.compressedSize > 0 && ze.size > ze.compressedSize * MAX_COMPRESSION_RATIO)
                    throw IOException("安全拦截：压缩比异常，疑似压缩炸弹")
                if (!ze.isDirectory && ze.size > 0) totalSize += ze.size
                if (totalSize > MAX_EXTRACT_BYTES) throw IOException("安全拦截：解压体积超过上限")
            }
        }
        val detected = detectEntriesFromPaths(paths)
        if (detected.isEmpty()) {
            throw IOException("该 ZIP 内未检测到受支持的语音识别或离线翻译模型文件")
        }
        val minRam = estimateMinRamGb(detected)
        val needMb = maxOf(
            detected.sumOf { it.unpackedMb.toLong() },
            (totalSize / (1024L * 1024L)).coerceAtLeast(1L)
        )
        return Inspection(
            ok = true,
            archiveKind = ArchiveKind.RAW_ZIP,
            packName = displayName,
            description = "兼容模式识别到 ${detected.size} 个离线模型",
            minRamGb = minRam,
            requiredStorageMb = needMb,
            entries = detected,
            manifest = null
        )
    }

    private fun inspectTarBz2(file: File, displayName: String): Inspection {
        // 对于 .tar.bz2 官方大包，避免预检时全量解压 BZip2，先靠文件名匹配，实在匹配不到再提示通用导入
        val lower = displayName.lowercase(Locale.US)
        val matched = ModelSpecs.all.firstOrNull { spec ->
            spec.dirNames.any { dir -> lower.contains(dir.lowercase(Locale.US)) } ||
                lower.contains(spec.id.lowercase(Locale.US))
        }
        val entries = if (matched != null) {
            listOf(
                PackEntry(
                    kind = "asr",
                    id = matched.id,
                    label = matched.label,
                    rootDir = matched.dirName,
                    unpackedMb = matched.unpackedMb,
                    ramMb = matched.ramMb
                )
            )
        } else {
            emptyList()
        }
        val minRam = if (entries.isNotEmpty()) estimateMinRamGb(entries) else 6
        val estMb = matched?.unpackedMb?.toLong() ?: ((file.length() * 2L) / (1024L * 1024L)).coerceAtLeast(50L)
        return Inspection(
            ok = true,
            archiveKind = ArchiveKind.TAR_BZ2,
            packName = matched?.label ?: displayName,
            description = if (matched != null) "官方 tar.bz2 离线模型包" else "通用 tar.bz2 模型包（解压后自动识别）",
            minRamGb = minRam,
            requiredStorageMb = estMb,
            entries = entries,
            manifest = null
        )
    }

    /** 根据归档内相对路径自动识别包含哪些 ASR / MT 模型 */
    internal fun detectEntriesFromPaths(paths: List<String>): List<PackEntry> {
        val normalized = paths.map { it.replace('\\', '/').trimStart('/') }
        val result = ArrayList<PackEntry>()
        for (spec in ModelSpecs.all) {
            val matchedDir = spec.dirNames.firstOrNull { dir ->
                val prefix = dir.trimEnd('/') + "/"
                normalized.any { it.startsWith(prefix) }
            }
            if (matchedDir != null) {
                result += PackEntry(
                    kind = "asr",
                    id = spec.id,
                    label = spec.label,
                    rootDir = matchedDir.trimEnd('/'),
                    unpackedMb = spec.unpackedMb,
                    ramMb = spec.ramMb
                )
            }
        }
        val hasOpusFrEn = normalized.any { it.startsWith("onnx/opus-fr-en/") || it.startsWith("opus-fr-en/") }
        val hasOpusEnZh = normalized.any { it.startsWith("onnx/opus-en-zh/") || it.startsWith("opus-en-zh/") }
        if (hasOpusFrEn && hasOpusEnZh) {
            result += PackEntry(
                kind = "mt",
                id = FreeTranslateParse.LOCAL_OPUS,
                label = "OPUS-MT 法→中离线翻译",
                rootDir = "onnx",
                unpackedMb = 282,
                ramMb = 600
            )
        }
        val hasNllb = normalized.any { it.startsWith("onnx/nllb-600m/") || it.startsWith("nllb-600m/") }
        if (hasNllb) {
            result += PackEntry(
                kind = "mt",
                id = FreeTranslateParse.LOCAL_NLLB,
                label = "NLLB-200 离线翻译",
                rootDir = "onnx",
                unpackedMb = 1100,
                ramMb = 2400
            )
        }
        return result
    }

    private fun estimateMinRamGb(entries: List<PackEntry>): Int {
        val peakRamMb = entries.maxOfOrNull { it.ramMb } ?: 0
        return when {
            peakRamMb >= 3000 -> 12
            peakRamMb >= 1400 -> 8
            peakRamMb > 0 -> 6
            else -> 0
        }
    }

    /**
     * 安全解压并导入到 [destModelsRoot]（即 `getExternalFilesDir(null)/models`）。
     * 单遍流式解压 + 同步 SHA-256 校验 + 临时目录原子替换，确保坏包或取消不污染已有模型。
     */
    fun extract(
        archiveFile: File,
        destModelsRoot: File,
        displayName: String? = null,
        verifyChecksums: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (doneBytes: Long, totalBytes: Long, stage: String) -> Unit = { _, _, _ -> }
    ): ImportResult {
        val info = inspect(archiveFile, displayName)
        if (!info.ok) {
            return ImportResult(false, info.packName, emptyList(), emptyList(), 0, 0L, info.error ?: "导入失败")
        }

        destModelsRoot.mkdirs()
        val staging = File(destModelsRoot, ".yubipack_staging_${System.currentTimeMillis()}")
        staging.mkdirs()

        try {
            val (extractedFiles, extractedBytes) = when (info.archiveKind) {
                ArchiveKind.YUBIPACK_ZIP, ArchiveKind.RAW_ZIP -> extractZipToStaging(
                    archiveFile = archiveFile,
                    staging = staging,
                    checksums = if (verifyChecksums) info.manifest?.checksums.orEmpty() else emptyMap(),
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
                ArchiveKind.TAR_BZ2 -> extractTarBz2ToStaging(
                    archiveFile = archiveFile,
                    staging = staging,
                    fallbackSpec = info.entries.firstOrNull { it.kind == "asr" }?.let { ModelSpecs.byIdOrNull(it.id) },
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
                ArchiveKind.UNKNOWN -> throw IOException("不支持的文件格式")
            }

            if (isCancelled()) {
                return ImportResult(false, info.packName, emptyList(), emptyList(), 0, 0L, "已取消导入")
            }

            onProgress(extractedBytes, extractedBytes, "正在安装模型目录…")
            val (asrIds, mtIds) = commitStaging(staging, destModelsRoot, info.manifest, isCancelled)
            if (isCancelled()) {
                return ImportResult(false, info.packName, emptyList(), emptyList(), 0, 0L, "已取消导入")
            }
            if (asrIds.isEmpty() && mtIds.isEmpty()) {
                return ImportResult(
                    ok = false,
                    packName = info.packName,
                    importedAsrIds = emptyList(),
                    importedMtIds = emptyList(),
                    extractedFiles = extractedFiles,
                    extractedBytes = extractedBytes,
                    message = "解压完成，但未发现完整的受支持模型文件（可能缺少必需权重或目录结构不匹配）"
                )
            }

            val summaryParts = ArrayList<String>()
            if (asrIds.isNotEmpty()) {
                val names = asrIds.map { ModelSpecs.byIdOrNull(it)?.short ?: it }
                summaryParts += "语音模型：${names.joinToString("、")}"
            }
            if (mtIds.isNotEmpty()) {
                val names = mtIds.map {
                    when (it) {
                        FreeTranslateParse.LOCAL_OPUS -> "OPUS 离线翻译"
                        FreeTranslateParse.LOCAL_NLLB -> "NLLB 离线翻译"
                        else -> it
                    }
                }
                summaryParts += "离线翻译：${names.joinToString("、")}"
            }

            return ImportResult(
                ok = true,
                packName = info.packName,
                importedAsrIds = asrIds,
                importedMtIds = mtIds,
                extractedFiles = extractedFiles,
                extractedBytes = extractedBytes,
                message = "导入成功（${summaryParts.joinToString("；")}）"
            )
        } catch (t: Throwable) {
            val msg = if (isCancelled()) "已取消导入" else (t.message ?: t.javaClass.simpleName)
            return ImportResult(false, info.packName, emptyList(), emptyList(), 0, 0L, msg)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractZipToStaging(
        archiveFile: File,
        staging: File,
        checksums: Map<String, String>,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long, String) -> Unit
    ): Pair<Int, Long> {
        var totalBytes = 0L
        ZipFile(archiveFile).use { zf ->
            val en = zf.entries()
            var archiveEntryCount = 0
            while (en.hasMoreElements()) {
                val ze = en.nextElement()
                if (++archiveEntryCount > MAX_EXTRACT_FILES) throw IOException("安全拦截：文件数量超过上限")
                if (!ze.isDirectory && ze.size > MAX_SINGLE_FILE_BYTES) throw IOException("安全拦截：单文件超过上限")
                if (!ze.isDirectory && ze.compressedSize > 0 && ze.size > ze.compressedSize * MAX_COMPRESSION_RATIO)
                    throw IOException("安全拦截：压缩比异常，疑似压缩炸弹")
                if (!ze.isDirectory && ze.name != MANIFEST_NAME && ze.size > 0) {
                    totalBytes += ze.size
                    if (totalBytes > MAX_EXTRACT_BYTES) throw IOException("安全拦截：解压体积超过上限")
                }
            }
            val verifiedPaths = HashSet<String>()
            val seenTargets = HashSet<String>()
            var doneBytes = 0L
            var fileCount = 0
            var lastReport = 0L
            val buf = ByteArray(256 * 1024)

            val en2 = zf.entries()
            while (en2.hasMoreElements()) {
                if (isCancelled()) throw IOException("已取消导入")
                val ze = en2.nextElement()
                val rel = ze.name.replace('\\', '/').trimStart('/')
                if (rel.isEmpty() || rel == MANIFEST_NAME) continue
                if (!isSafeRelativePath(rel)) {
                    throw IOException("安全拦截：非法路径 $rel")
                }

                // 兼容裸 opus-fr-en/ 未包 onnx/ 前缀的 ZIP
                val normalizedRel = when {
                    rel.startsWith("opus-fr-en/") || rel.startsWith("opus-en-zh/") || rel.startsWith("nllb-600m/") ->
                        "onnx/$rel"
                    else -> rel
                }
                val outFile = File(staging, normalizedRel)
                if (!outFile.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                    throw IOException("安全拦截：路径越界 $rel")
                }
                if (!seenTargets.add(outFile.canonicalPath)) throw IOException("安全拦截：重复归一化目标路径 $rel")

                if (ze.isDirectory) {
                    outFile.mkdirs()
                    continue
                }
                outFile.parentFile?.mkdirs()

                val expectedSha = checksums[rel]
                val md = if (expectedSha != null) MessageDigest.getInstance("SHA-256") else null

                zf.getInputStream(ze).use { input ->
                    FileOutputStream(outFile).use { out ->
                        while (true) {
                            if (isCancelled()) throw IOException("已取消导入")
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            md?.update(buf, 0, n)
                            doneBytes += n
                            if (doneBytes > MAX_EXTRACT_BYTES) {
                                throw IOException("安全拦截：解压体积超过上限（10 GB），疑似异常压缩包")
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 250) {
                                val stage = if (md != null) "解压并校验中…" else "解压模型中…"
                                onProgress(doneBytes, totalBytes, stage)
                                lastReport = now
                            }
                        }
                    }
                }

                if (md != null && expectedSha != null) {
                    val actual = toHex(md.digest())
                    if (!actual.equals(expectedSha, ignoreCase = true)) {
                        throw IOException(
                            "文件校验失败（可能网盘下载不完整）：$rel（期望 ${expectedSha.take(10)}…，实际 ${actual.take(10)}…）"
                        )
                    }
                    verifiedPaths += rel
                }
                fileCount++
            }

            // 确认清单里声明校验的每个文件都真实存在
            for (requiredPath in checksums.keys) {
                if (requiredPath !in verifiedPaths) {
                    throw IOException("模型包不完整，缺少文件：$requiredPath")
                }
            }
            onProgress(doneBytes, totalBytes.coerceAtLeast(doneBytes), "校验通过")
            return fileCount to doneBytes
        }
    }

    private fun extractTarBz2ToStaging(
        archiveFile: File,
        staging: File,
        fallbackSpec: ModelSpec?,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long, String) -> Unit
    ): Pair<Int, Long> {
        val totalArchiveBytes = archiveFile.length().coerceAtLeast(1L)
        var doneBytes = 0L
        var fileCount = 0
        val seenTargets = HashSet<String>()
        var lastReport = 0L
        val buf = ByteArray(256 * 1024)

        FileInputStream(archiveFile).use { fin ->
            BZip2CompressorInputStream(fin, true).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    var entry = tar.nextTarEntry
                    while (entry != null) {
                        if (isCancelled()) throw IOException("已取消导入")
                        val raw = entry.name.replace('\\', '/')
                        if (!isSafeRelativePath(raw) || entry.isSymbolicLink || entry.isLink || entry.isBlockDevice || entry.isCharacterDevice || entry.isFIFO)
                            throw IOException("安全拦截：tar 包含非法条目 $raw")
                        if (raw.isNotEmpty()) {
                            // 保留顶层目录名（因为官方 sherpa-onnx-*.tar.bz2 顶层目录就是 spec.dirName）
                            val targetRel = if (raw.contains('/')) {
                                raw
                            } else if (fallbackSpec != null) {
                                "${fallbackSpec.dirName}/$raw"
                            } else {
                                raw
                            }
                            val outFile = File(staging, targetRel)
                            if (!outFile.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                                throw IOException("安全拦截：路径越界 $raw")
                            }
                            if (!seenTargets.add(outFile.canonicalPath)) throw IOException("安全拦截：重复归一化目标路径 $raw")
                            if (++fileCount > MAX_EXTRACT_FILES) throw IOException("安全拦截：文件数量超过上限")
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else if (!entry.isFile) {
                                throw IOException("安全拦截：tar 包含特殊文件 $raw")
                            } else {
                                if (entry.size > MAX_SINGLE_FILE_BYTES) throw IOException("安全拦截：单文件超过上限")
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out ->
                                    while (true) {
                                        if (isCancelled()) throw IOException("已取消导入")
                                        val n = tar.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        doneBytes += n
                                        if (doneBytes > MAX_EXTRACT_BYTES) {
                                            throw IOException("安全拦截：解压体积超过上限（10 GB），疑似异常压缩包")
                                        }
                                        val now = System.currentTimeMillis()
                                        if (now - lastReport > 250) {
                                            onProgress(doneBytes, totalArchiveBytes * 2L, "正在解压 tar.bz2…")
                                            lastReport = now
                                        }
                                    }
                                }
                            }
                        }
                        entry = tar.nextTarEntry
                    }
                }
            }
        }
        onProgress(doneBytes, doneBytes, "解压完成")
        return fileCount to doneBytes
    }

    private data class PlannedSwap(
        val src: File,
        val dst: File,
        var backup: File? = null,
        var movedIn: Boolean = false
    )

    /**
     * 把 staging 里校验完整的 ASR / MT 模型目录以事务方式替换进 destModelsRoot：
     *  1. 若带 manifest.entries，先核对每一条声明的模型目录在 staging 里都完整，防止“半残包”写盘；
     *  2. 任一条目在替换中失败或用户取消，按逆序完整回滚所有已替换目录，绝不破坏用户原有模型；
     *  3. 绝不走“先删旧目录再复制”的破坏性分支。
     */
    private fun commitStaging(
        staging: File,
        destModelsRoot: File,
        manifest: Manifest?,
        isCancelled: () -> Boolean
    ): Pair<List<String>, List<String>> {
        val plans = ArrayList<PlannedSwap>()
        val importedAsr = LinkedHashSet<String>()
        val importedMt = LinkedHashSet<String>()

        if (manifest != null && manifest.entries.isNotEmpty()) {
            for (entry in manifest.entries) {
                if (isCancelled()) throw IOException("已取消导入")
                when (entry.kind) {
                    "asr" -> {
                        val spec = ModelSpecs.byIdOrNull(entry.id)
                            ?: throw IOException("暂不支持此离线包中的语音模型：${entry.id}")
                        val declaredDir = File(staging, entry.rootDir)
                        val foundDir = when {
                            spec.isComplete(declaredDir) -> declaredDir
                            else -> spec.resolve(staging)
                        } ?: throw IOException("模型包不完整：${entry.label} 缺少必需权重文件")
                        plans += PlannedSwap(foundDir, File(destModelsRoot, foundDir.name))
                        importedAsr += spec.id
                    }
                    "mt" -> {
                        val stagingOnnx = File(staging, "onnx")
                        val destOnnx = File(destModelsRoot, "onnx")
                        when (entry.id) {
                            FreeTranslateParse.LOCAL_OPUS -> {
                                val frEn = File(stagingOnnx, "opus-fr-en")
                                val enZh = File(stagingOnnx, "opus-en-zh")
                                if (!isValidMtStageDir(frEn) || !isValidMtStageDir(enZh)) {
                                    throw IOException("模型包不完整：OPUS-MT 离线翻译缺少必需文件")
                                }
                                plans += PlannedSwap(frEn, File(destOnnx, "opus-fr-en"))
                                plans += PlannedSwap(enZh, File(destOnnx, "opus-en-zh"))
                                importedMt += FreeTranslateParse.LOCAL_OPUS
                            }
                            FreeTranslateParse.LOCAL_NLLB -> {
                                val nllb = File(stagingOnnx, "nllb-600m")
                                if (!isValidNllbDir(nllb)) {
                                    throw IOException("模型包不完整：NLLB 离线翻译缺少必需文件")
                                }
                                plans += PlannedSwap(nllb, File(destOnnx, "nllb-600m"))
                                importedMt += FreeTranslateParse.LOCAL_NLLB
                            }
                            else -> throw IOException("暂不支持此离线翻译模型：${entry.id}")
                        }
                    }
                }
            }
        } else {
            // 无 manifest（原生 .zip / .tar.bz2）：自动扫描识别
            for (spec in ModelSpecs.all) {
                val foundInStaging = spec.resolve(staging) ?: continue
                plans += PlannedSwap(foundInStaging, File(destModelsRoot, foundInStaging.name))
                importedAsr += spec.id
            }
            val stagingOnnx = File(staging, "onnx")
            if (stagingOnnx.isDirectory) {
                val destOnnx = File(destModelsRoot, "onnx")
                val frEn = File(stagingOnnx, "opus-fr-en")
                val enZh = File(stagingOnnx, "opus-en-zh")
                if (isValidMtStageDir(frEn) && isValidMtStageDir(enZh)) {
                    plans += PlannedSwap(frEn, File(destOnnx, "opus-fr-en"))
                    plans += PlannedSwap(enZh, File(destOnnx, "opus-en-zh"))
                    importedMt += FreeTranslateParse.LOCAL_OPUS
                }
                val nllb = File(stagingOnnx, "nllb-600m")
                if (isValidNllbDir(nllb)) {
                    plans += PlannedSwap(nllb, File(destOnnx, "nllb-600m"))
                    importedMt += FreeTranslateParse.LOCAL_NLLB
                }
            }
        }

        if (plans.isEmpty()) return emptyList<String>() to emptyList()

        val ts = System.currentTimeMillis()
        try {
            for ((idx, plan) in plans.withIndex()) {
                if (isCancelled()) throw IOException("已取消导入")
                plan.dst.parentFile?.mkdirs()
                if (plan.dst.exists()) {
                    val bak = File(plan.dst.parentFile, "${plan.dst.name}.bak_${ts}_$idx")
                    if (!plan.dst.renameTo(bak)) {
                        throw IOException("无法备份原有模型目录：${plan.dst.name}，已中止以免损坏原数据")
                    }
                    plan.backup = bak
                }
                moveOrCopyAtomically(plan.src, plan.dst)
                plan.movedIn = true
            }
        } catch (t: Throwable) {
            // 全量逆序回滚：恢复已替换与已备份的旧目录
            for (plan in plans.asReversed()) {
                if (plan.movedIn) {
                    runCatching { plan.dst.deleteRecursively() }
                }
                val bak = plan.backup
                if (bak != null && bak.exists()) {
                    runCatching {
                        if (!bak.renameTo(plan.dst)) {
                            bak.copyRecursively(plan.dst, overwrite = true)
                            bak.deleteRecursively()
                        }
                    }
                }
            }
            throw t
        }

        // 全部条目落位成功后再统一清理备份
        for (plan in plans) {
            plan.backup?.let { runCatching { it.deleteRecursively() } }
        }

        return importedAsr.toList() to importedMt.toList()
    }

    private fun moveOrCopyAtomically(src: File, dst: File) {
        if (src.renameTo(dst)) return
        val tmpNew = File(dst.parentFile, "${dst.name}.new_${System.currentTimeMillis()}")
        try {
            src.copyRecursively(tmpNew, overwrite = true)
            if (!tmpNew.renameTo(dst)) {
                throw IOException("无法落位新模型目录：${dst.name}")
            }
        } catch (t: Throwable) {
            tmpNew.deleteRecursively()
            throw t
        }
    }

    private fun isValidMtStageDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val hasEnc = File(dir, "encoder.int8.onnx").let { it.isFile && it.length() > 0 }
        val hasDec = (File(dir, "decoder_init.int8.onnx").let { it.isFile && it.length() > 0 } &&
            File(dir, "decoder_past.int8.onnx").let { it.isFile && it.length() > 0 }) ||
            File(dir, "decoder.int8.onnx").let { it.isFile && it.length() > 0 }
        val hasSrc = File(dir, "spm_source.bin").isFile || File(dir, "spm_source.json").isFile
        val hasTgt = File(dir, "spm_target.bin").isFile || File(dir, "spm_target.json").isFile
        return hasEnc && hasDec && hasSrc && hasTgt
    }

    private fun isValidNllbDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val hasEnc = File(dir, "encoder.int8.onnx").let { it.isFile && it.length() > 0 }
        val hasDec = (File(dir, "decoder_init.int8.onnx").let { it.isFile && it.length() > 0 } &&
            File(dir, "decoder_past.int8.onnx").let { it.isFile && it.length() > 0 }) ||
            File(dir, "decoder.int8.onnx").let { it.isFile && it.length() > 0 }
        val hasTok = File(dir, "nllb_tok.bin").isFile || File(dir, "nllb_tok.json").isFile
        return hasEnc && hasDec && hasTok
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}

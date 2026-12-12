package com.yg.frenchasr.cloud

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.yg.frenchasr.core.DeviceProbe
import com.yg.frenchasr.core.DeviceReport
import com.yg.frenchasr.core.PackFitResult
import com.yg.frenchasr.core.YubiPack
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 端离线模型包导入器：
 *  - 承接「点开 .yubipack / .tar.bz2 / .zip 用语笔打开（ACTION_VIEW / ACTION_SEND）」与「App 内 SAF 选文件」；
 *  - 把 content:// URI 流式暂存到私有缓存目录（无需申请任何敏感存储权限），完成预检与手机性能适配评估；
 *  - 用户点确认后在后台线程单遍流式解压 + SHA-256 校验，完成或取消时自动清理暂存文件。
 */
class ModelImporter(private val ctx: Context, private val modelsRoot: File) {

    private val cacheDir: File = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "import_cache")

    data class PreparedImport(
        val displayName: String,
        val archiveFile: File,
        val isTempCopy: Boolean,
        val sizeBytes: Long,
        val inspection: YubiPack.Inspection,
        val deviceReport: DeviceReport,
        val fitResult: PackFitResult
    ) {
        fun cleanup() {
            if (isTempCopy) {
                runCatching { archiveFile.delete() }
            }
        }
    }

    class ImportJob(private val task: (ImportJob) -> Unit) {
        private val cancelled = AtomicBoolean(false)
        private var thread: Thread? = null

        fun start(): ImportJob {
            thread = Thread({ if (!cancelled.get()) task(this) }, "yubipack-import").apply {
                isDaemon = true
                start()
            }
            return this
        }

        fun cancel() {
            cancelled.set(true)
            thread?.interrupt()
        }

        fun isCancelled(): Boolean = cancelled.get()
    }

    init {
        cacheDir.mkdirs()
    }

    /** 清理超过 24 小时的异常退出遗留暂存文件（避免误删正在进行中的大包读取） */
    fun cleanupStaleCache() {
        runCatching {
            val cutoff = 24L * 60L * 60L * 1000L
            cacheDir.listFiles()?.forEach { f ->
                if (System.currentTimeMillis() - f.lastModified() > cutoff) {
                    f.deleteRecursively()
                }
            }
        }
    }

    /**
     * 阶段一（后台线程调用）：读取 URI 到本地可随机访问文件（ZipFile 需要随机访问）→ 预检清单 → 结合本机性能评级。
     */
    fun prepareFromUri(
        uri: Uri,
        isCancelled: () -> Boolean = { false },
        onCopyProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): PreparedImport {
        val (displayName, knownSize) = queryMeta(uri)
        val report = DeviceProbe.probe(ctx, modelsRoot)

        // 若是可直接读的本地 file://，零拷贝直接预检
        val directFile = if (uri.scheme.equals("file", ignoreCase = true)) {
            uri.path?.let { File(it) }?.takeIf { it.isFile && it.canRead() }
        } else null

        val archiveFile: File
        val isTempCopy: Boolean
        if (directFile != null) {
            archiveFile = directFile
            isTempCopy = false
        } else {
            // 复制前按同卷双份峰值预算检查空间（缓存副本 + 解压 staging + 400MB 安全缓冲）
            if (knownSize > 0L) {
                val archiveMb = (knownSize / (1024L * 1024L)).coerceAtLeast(1L)
                val peakNeedMb = (archiveMb * 22L) / 10L + 400L
                if (report.specs.freeStorageMb in 1 until peakNeedMb) {
                    val needGb = String.format(java.util.Locale.US, "%.1f", peakNeedMb / 1024.0)
                    val freeGb = String.format(java.util.Locale.US, "%.1f", report.specs.freeStorageMb / 1024.0)
                    throw IOException(
                        "手机剩余空间不足：当前仅剩 ${freeGb}GB，读取并解压该离线包需要约 ${needGb}GB 临时空间（导入完成后会自动释放缓存），请先清理空间再试。"
                    )
                }
            }
            cacheDir.mkdirs()
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_").take(80)
            archiveFile = File(cacheDir, "import_${System.currentTimeMillis()}_$safeName")
            isTempCopy = true
            try {
                copyUriToFile(uri, archiveFile, knownSize, isCancelled, onCopyProgress)
            } catch (t: Throwable) {
                archiveFile.delete()
                throw t
            }
        }

        // 缓存副本已落盘后再测一次真实剩余空间，作为解压前的二次安全闸门
        val postCopyReport = DeviceProbe.probe(ctx, modelsRoot)
        val inspection = YubiPack.inspect(archiveFile, displayName)
        val fitResult = if (inspection.ok) {
            postCopyReport.evaluatePack(inspection.minRamGb, inspection.requiredStorageMb)
        } else {
            PackFitResult(false, PackFitResult.Severity.BLOCK, inspection.error ?: "无法识别该模型包")
        }

        return PreparedImport(
            displayName = displayName,
            archiveFile = archiveFile,
            isTempCopy = isTempCopy,
            sizeBytes = archiveFile.length(),
            inspection = inspection,
            deviceReport = postCopyReport,
            fitResult = fitResult
        )
    }

    /** 阶段二：后台执行解压、SHA-256 校验并安装到 modelsRoot，结束后自动清理暂存文件 */
    fun importPrepared(
        prepared: PreparedImport,
        onProgress: (doneBytes: Long, totalBytes: Long, stage: String) -> Unit,
        onDone: (YubiPack.ImportResult) -> Unit
    ): ImportJob = ImportJob { job ->
        val result = try {
            YubiPack.extract(
                archiveFile = prepared.archiveFile,
                destModelsRoot = modelsRoot,
                displayName = prepared.displayName,
                verifyChecksums = true,
                isCancelled = { job.isCancelled() },
                onProgress = onProgress
            )
        } finally {
            prepared.cleanup()
        }
        onDone(result)
    }.start()

    private fun copyUriToFile(
        uri: Uri,
        dst: File,
        totalBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit
    ) {
        val ins = ctx.contentResolver.openInputStream(uri)
            ?: throw IOException("无法读取所选文件（权限已失效或文件已被移动），请重新选择")
        var copied = 0L
        var lastReport = 0L
        val buf = ByteArray(256 * 1024)
        ins.use { input ->
            FileOutputStream(dst).use { out ->
                while (true) {
                    if (isCancelled()) throw IOException("已取消读取")
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                    val now = System.currentTimeMillis()
                    if (now - lastReport > 200) {
                        onProgress(copied, totalBytes)
                        lastReport = now
                    }
                }
            }
        }
        onProgress(copied, totalBytes.coerceAtLeast(copied))
    }

    private fun queryMeta(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) name = cursor.getString(nameIdx)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
        }
        val rawName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "offline_model.yubipack"
        // 清理微信接收后自动追加的 .1 / (1) 等重名尾巴，让确认弹窗展示名更清爽
        val finalName = rawName.replace(Regex("(\\.yubipack)\\.\\d+$", RegexOption.IGNORE_CASE), "$1")
        return finalName to size
    }
}

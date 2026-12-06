package com.yg.frenchasr.cloud

import android.content.Context
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.TarBz2
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模型管理：App 内断点下载 .tar.bz2 → 纯 Kotlin 解压 → 放 getExternalFilesDir(models)。
 * Android/data/<包名>/files/models/ 可直接用电脑 MTP 或 adb push 覆盖，无需 root。
 */
class ModelManager(private val ctx: Context) {

    val root: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models")
    private val downloadDir: File = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "downloads")

    init {
        root.mkdirs()
        downloadDir.mkdirs()
    }

    enum class State { READY, PARTIAL, MISSING }

    data class Status(val spec: ModelSpec, val state: State, val dir: File?, val bytes: Long)

    fun dirOf(spec: ModelSpec): File = File(root, spec.dirName)

    fun status(spec: ModelSpec): Status {
        val found = spec.resolve(root)
        if (found != null) return Status(spec, State.READY, found, sizeOf(found))
        val partial = spec.dirNames.map { File(root, it) }.firstOrNull { it.exists() }
        return Status(spec, if (partial != null) State.PARTIAL else State.MISSING, found, partial?.let { sizeOf(it) } ?: 0)
    }

    fun allStatus(): List<Status> = ModelSpecs.all.map { status(it) }

    fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun delete(spec: ModelSpec): Boolean {
        var ok = true
        for (name in spec.dirNames) {
            val d = File(root, name)
            if (d.exists()) ok = d.deleteRecursively() && ok
        }
        File(downloadDir, "${spec.id}.tar.bz2").delete()
        File(downloadDir, "${spec.id}.tar.bz2.part").delete()
        return ok
    }

    fun urlOf(spec: ModelSpec): String = BASE + spec.dirNames.first().removeSuffix("/") + ".tar.bz2"

    class Job(private val spec: ModelSpec, private val task: (Job) -> Unit) {
        private val cancelled = AtomicBoolean(false)
        private var thread: Thread? = null
        fun start(): Job {
            thread = Thread({ if (!cancelled.get()) task(this@Job) }, "model-dl-${spec.id}").apply {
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

    /**
     * 下载 + 解压。onProgress(已下载字节, 总字节, 速度文本, 阶段文本)。
     * 断点续传：保留 .part 文件，下次用 Range 续传。
     * 用户取消时：立刻断开连接、保留 .part，并以「已取消」而非「失败」收尾。
     */
    fun download(
        spec: ModelSpec,
        onProgress: (downloaded: Long, total: Long, speed: String, stage: String) -> Unit,
        onDone: (ok: Boolean, msg: String) -> Unit
    ): Job {
        val target = File(downloadDir, "${spec.id}.tar.bz2")
        val part = File(downloadDir, "${spec.id}.tar.bz2.part")
        return Job(spec) { job ->
            var ok = false
            var msg = ""
            try {
                onProgress(0, 0, "", "连接中…")
                val finished = fetchResumable(urlOf(spec), part, onProgress) { job.isCancelled() }
                if (!finished) {
                    msg = "已取消（已下载 ${Fmt.mb(part.length())}，下次可继续）"
                } else {
                    if (!part.renameTo(target)) {
                        throw IOException("重命名失败：${part.absolutePath} → ${target.absolutePath}（目标已存在或无写权限）")
                    }
                    onProgress(target.length(), target.length(), "", "解压中…")
                    TarBz2.extract(target, root)
                    target.delete()
                    val st = status(spec)
                    ok = st.state == State.READY
                    msg = if (ok) "已就绪：${Fmt.mb(st.bytes)}" else "解压完成但缺少必需文件"
                }
            } catch (t: Throwable) {
                // 取消时线程会被 interrupt，读循环/连接抛出的异常不算「失败」
                msg = if (job.isCancelled()) {
                    "已取消（已下载 ${Fmt.mb(part.length())}，下次可继续）"
                } else {
                    t.message ?: t.javaClass.simpleName
                }
            }
            onDone(ok, msg)
        }
    }

    /**
     * Range 续传下载到 [part]。
     * @param isCancelled 取消检查：每次读循环都查一次，取消后立即退出并保留已下载的字节
     * @return true 表示文件已完整落盘；false 表示被用户取消
     */
    private fun fetchResumable(
        url: String,
        part: File,
        onProgress: (Long, Long, String, String) -> Unit,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        var existing = if (part.exists()) part.length() else 0L
        var conn = openRange(url, existing)
        if (isCancelled()) {
            conn.disconnect()
            return false
        }
        if (conn.responseCode == 416) {
            // 请求的 Range 越界：说明 .part 已经覆盖整个文件
            conn.disconnect()
            return true
        }
        if (conn.responseCode != 206 && existing > 0) {
            part.delete()
            existing = 0
            conn.disconnect()
            conn = openRange(url, 0)
        }
        val total = existing + (conn.contentLengthLong.takeIf { it > 0 } ?: 0)
        val t0 = System.currentTimeMillis()
        var downloaded = existing
        var lastReport = 0L
        var cancelled = false
        try {
            conn.inputStream.use { input ->
                FileOutputStream(part, true).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        // 取消检查必须在每次读之前：read() 可能阻塞到 readTimeout
                        if (isCancelled()) {
                            cancelled = true
                            break
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 400) {
                            val dt = (now - t0) / 1000.0
                            val speed = if (dt > 0) Fmt.speed((downloaded - existing) / dt) else ""
                            onProgress(downloaded, total, speed, "下载中…")
                            lastReport = now
                        }
                    }
                }
            }
        } finally {
            // 无论正常结束还是取消/异常，都断开连接，别让 socket 继续占着
            conn.disconnect()
        }
        if (cancelled) {
            onProgress(downloaded, total, "", "已取消，已下载部分已保留")
            return false
        }
        onProgress(downloaded, total, "", "下载完成")
        return true
    }

    private fun openRange(url: String, from: Long): HttpURLConnection {
        val u = URL(url)
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = 20000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "FrenchAsrWorkbench/1.0")
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        return c
    }

    /** 用户从电脑拷完模型后，重新扫描（这里只是重新读盘状态，不需要缓存） */
    fun rescan(): List<Status> = allStatus()

    companion object {
        const val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    }
}

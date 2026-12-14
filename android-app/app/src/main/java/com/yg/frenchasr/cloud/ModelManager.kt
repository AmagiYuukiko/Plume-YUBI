package com.yg.frenchasr.cloud

import android.content.Context
import com.yg.frenchasr.core.DiarizationDownload
import com.yg.frenchasr.core.DiarizationDownloadProgress
import com.yg.frenchasr.core.DiarizationModels
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.GITHUB_BASE
import com.yg.frenchasr.core.MirrorCandidate
import com.yg.frenchasr.core.ModelDownloadSource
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
 *
 * 下载侧（P1-2）：
 *  - 多源回退：自定义镜像 → GitHub 直连 → 国内加速镜像 → ModelScope（见 [ModelDownloadSource]）；
 *  - 断点续传：`.part` + Range；换源后服务器若不认 Range（回 200），自动丢掉 `.part` 从这个源重下；
 *  - 完整性：落盘后按登记的 SHA-256 校验（没登记就跳过），坏包直接删掉、绝不解压。
 */
class ModelManager(private val ctx: Context) {

    val root: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models")
    private val downloadDir: File = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "downloads")

    /**
     * 用户自定义的镜像根地址（例：`https://mirror.example.com/models`，内部会补上结尾 `/`）。
     * 只影响之后发起的下载；空白 / null 表示只用内置三源。
     */
    @Volatile
    var customMirrorBase: String? = null

    /**
     * 额外的 SHA-256 清单（`ModelSpec.id` → 64 位 hex），优先级高于 [ModelDownloadSource.EXPECTED_SHA256]。
     * 默认空 = 不校验。**不要填编造的哈希**，否则所有下载都会在最后一步被判失败。
     */
    @Volatile
    var sha256Overrides: Map<String, String> = emptyMap()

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

    /** 首选直连地址（GitHub 官方 Releases）；实际下载会按 [ModelDownloadSource] 的顺序多源回退。 */
    fun urlOf(spec: ModelSpec): String = GITHUB_BASE + ModelDownloadSource.archiveFileName(spec)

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
     * 下载 + 校验 + 解压。onProgress(已下载字节, 总字节, 速度文本, 阶段文本)。
     *
     * 行为约定：
     *  - 多源回退：一个源连不上 / HTTP 404 / 403 / 5xx 时换下一个，文案里带上镜像名；
     *  - 断点续传：保留 `.part`，下次用 Range 续传；换源后对方不支持 Range 就从头下；
     *  - 用户取消：立刻断开连接、保留 `.part`，**不再试后面剩下的镜像**，以「已取消」而非「失败」收尾；
     *  - 落盘后按 SHA-256 清单校验（没登记就跳过），不一致就删包报错，绝不把坏包解压进模型目录。
     */
    fun download(
        spec: ModelSpec,
        onProgress: (downloaded: Long, total: Long, speed: String, stage: String) -> Unit,
        onDone: (ok: Boolean, msg: String) -> Unit
    ): Job {
        val target = File(downloadDir, "${spec.id}.tar.bz2")
        val part = File(downloadDir, "${spec.id}.tar.bz2.part")
        // 调用瞬间就把源列表和哈希清单定下来，避免下载途中被 UI 改到一半
        val mirrors = ModelDownloadSource.candidatesFor(spec, customMirrorBase)
        val overrides = sha256Overrides

        fun keptBytes(): Long = when {
            part.exists() -> part.length()
            target.exists() -> target.length()
            else -> 0L
        }

        return Job(spec) { job ->
            var ok = false
            var msg = ""
            try {
                var finished = false
                var cancelled = false
                val failures = ArrayList<String>()
                // 记录当前 .part 是哪个源下出来的：换源之后不能盲目相信旧的 Range 续传
                var mirrorTag: String? = null

                for (candidate in mirrors) {
                    if (job.isCancelled()) {
                        cancelled = true
                        break
                    }
                    onProgress(keptBytes(), 0, "", "连接 ${candidate.name}…")
                    try {
                        val allowResume = mirrorTag == null || mirrorTag == candidate.name
                        val result = fetchResumable(candidate, part, allowResume, onProgress) { job.isCancelled() }
                        if (result == Fetch.DONE) {
                            finished = true
                            mirrorTag = candidate.name
                            break
                        }
                        // 用户取消：立刻停手，不再试后面剩下的镜像
                        cancelled = true
                        break
                    } catch (t: Throwable) {
                        if (job.isCancelled()) {
                            cancelled = true
                            break
                        }
                        val code = (t as? HttpStatusException)?.code
                        if (code != null && !ModelDownloadSource.isRetryableHttpStatus(code)) throw t
                        failures += "${candidate.name}：${t.message ?: t.javaClass.simpleName}"
                    }
                }

                if (cancelled) {
                    msg = "已取消（已下载 ${Fmt.mb(keptBytes())}，下次可继续）"
                } else if (!finished) {
                    throw IOException(
                        if (failures.isEmpty()) "没有可用的下载源" else "所有下载源都失败了：${failures.joinToString("；")}"
                    )
                } else {
                    // Android 上 renameTo 遇到已存在的目标会失败，先把旧文件删干净
                    if (target.exists() && !target.delete()) {
                        throw IOException("无法删除旧文件：${target.absolutePath}")
                    }
                    if (!part.renameTo(target)) {
                        throw IOException("重命名失败：${part.absolutePath} → ${target.absolutePath}（目标已存在或无写权限）")
                    }

                    val expected = ModelDownloadSource.expectedSha256(spec.id, overrides)
                    if (expected.isNullOrBlank()) {
                        target.delete()
                        throw IOException("拒绝自动解压：模型 ${spec.id} 没有内置 SHA-256，请显式提供有效哈希")
                    }
                    onProgress(target.length(), target.length(), "", "校验 SHA256…")
                    val check = ModelDownloadSource.verifySha256(target, expected)
                    if (!check.first) {
                        val actual = check.second
                        // 坏包绝不解压：删掉，下次重新下载
                        target.delete()
                        throw IOException(
                            "SHA256 校验失败：期望 ${expected.orEmpty().take(12)}…，实际 ${actual.take(12)}…"
                        )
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
                    "已取消（已下载 ${Fmt.mb(keptBytes())}，下次可继续）"
                } else {
                    t.message ?: t.javaClass.simpleName
                }
            }
            onDone(ok, msg)
        }
    }

    /** 一次 fetch 的结果：整包落盘 / 用户取消。 */
    private enum class Fetch { DONE, CANCELLED }

    /** 服务器回了不能接受的状态码；[code] 用来判断值不值得换镜像重试。 */
    private class HttpStatusException(val code: Int, mirror: String) :
        IOException("HTTP $code ($mirror)")

    /**
     * 从单个镜像 Range 续传下载到 [part]。
     *
     * @param allowResume false 表示不信任已有的 `.part`（例如上一次是从别的镜像下的），直接从头下
     * @param isCancelled 取消检查：每次读循环都查一次，取消后立即退出并保留已下载的字节
     * @return [Fetch.DONE] 文件已完整落盘；[Fetch.CANCELLED] 被用户取消
     * @throws IOException 连接/HTTP 状态异常（由调用方决定是否换下一个镜像）
     */
    private fun fetchResumable(
        candidate: MirrorCandidate,
        part: File,
        allowResume: Boolean,
        onProgress: (Long, Long, String, String) -> Unit,
        isCancelled: () -> Boolean = { false }
    ): Fetch {
        var existing = if (allowResume && part.exists()) part.length() else 0L
        if (existing <= 0L && part.exists()) {
            // 换源或空文件：从头开始，别把别人的半截文件拼进来
            part.delete()
            existing = 0L
        }
        var conn = openRange(candidate.url, existing)
        try {
            var code = conn.responseCode
            if (code == 416) {
                // 请求的 Range 越界：说明 .part 已经覆盖整个文件
                return Fetch.DONE
            }
            if (code != 200 && code != 206) throw HttpStatusException(code, candidate.name)
            if (existing > 0 && code != 206) {
                // 服务器不接受续传（换镜像后很常见）：丢掉旧 .part，从这个源重下整包
                conn.disconnect()
                part.delete()
                existing = 0L
                conn = openRange(candidate.url, 0)
                code = conn.responseCode
                if (code == 416) return Fetch.DONE
                if (code != 200 && code != 206) throw HttpStatusException(code, candidate.name)
            }
            return streamBody(conn, part, existing, onProgress, isCancelled)
        } finally {
            conn.disconnect()
        }
    }

    /** 把响应体追加写进 [part]，边写边报进度。 */
    private fun streamBody(
        conn: HttpURLConnection,
        part: File,
        existing: Long,
        onProgress: (Long, Long, String, String) -> Unit,
        isCancelled: () -> Boolean
    ): Fetch {
        val total = existing + (conn.contentLengthLong.takeIf { it > 0 } ?: 0L)
        val t0 = System.currentTimeMillis()
        var downloaded = existing
        var lastReport = 0L
        var cancelled = false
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
        if (cancelled) {
            onProgress(downloaded, total, "", "已取消，已下载部分已保留")
            return Fetch.CANCELLED
        }
        // 连接提前断掉时不能当成功：交给调用方换镜像或下次续传
        if (total > existing && part.length() < total) {
            throw IOException("连接中断：已下载 ${part.length()} / $total 字节，可换源继续")
        }
        onProgress(downloaded, total, "", "下载完成")
        return Fetch.DONE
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

    // ──────────────────── 说话人分离两件套一键下载（Pyannote + 3D-Speaker） ────────────────────

    class DiarizationJob(private val task: (DiarizationJob) -> Unit) {
        private val cancelled = AtomicBoolean(false)
        private var thread: Thread? = null

        fun start(): DiarizationJob {
            thread = Thread({ if (!cancelled.get()) task(this@DiarizationJob) }, "diarization-dl").apply {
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

    /** 清理已安装的说话人分离模型与残留 `.part` 文件（不触碰其他 ASR 模型）。 */
    fun deleteDiarization(): Boolean = DiarizationDownload.cleanInstalled(root)

    /**
     * 一键顺序下载说话人分离两件套到 `models/diarization/`：
     *  1. Pyannote 分段压缩包（~7 MB）→ SHA-256 校验 → 解压；
     *  2. 3D-Speaker 声纹 `.onnx`（~38 MB）→ SHA-256 校验 → 直接落盘。
     */
    fun downloadDiarization(
        preferChinaMirrors: Boolean = true,
        onProgress: (DiarizationDownloadProgress) -> Unit,
        onDone: (ok: Boolean, msg: String) -> Unit
    ): DiarizationJob {
        val plans = DiarizationDownload.buildPlan(
            customMirrorBase = customMirrorBase,
            preferChinaMirrors = preferChinaMirrors,
            sha256Overrides = sha256Overrides
        )
        val dir = DiarizationDownload.targetDir(root)

        return DiarizationJob { job ->
            var ok = false
            var msg = ""
            try {
                dir.mkdirs()
                var cancelled = false

                for ((stepIdx, plan) in plans.withIndex()) {
                    if (job.isCancelled()) {
                        cancelled = true
                        break
                    }
                    // 该项若已就绪可直接跳过，方便半路重来
                    val target = DiarizationDownload.targetFile(root, plan)
                    val part = DiarizationDownload.partFile(root, plan)
                    val alreadyReady = if (plan.needsExtract) {
                        val segDir = File(dir, DiarizationModels.SEG_DIR)
                        File(segDir, "model.onnx").let { it.isFile && it.length() > 0L } ||
                            File(segDir, "model.int8.onnx").let { it.isFile && it.length() > 0L }
                    } else {
                        target.isFile && target.length() > 0L
                    }
                    if (alreadyReady) {
                        onProgress(DiarizationDownload.progressFor(plans, stepIdx, 1L, 1L, "已就绪，跳过"))
                        continue
                    }

                    var finished = false
                    val failures = ArrayList<String>()
                    var mirrorTag: String? = null

                    for (candidate in plan.candidates) {
                        if (job.isCancelled()) {
                            cancelled = true
                            break
                        }
                        val existing = if (part.exists()) part.length() else 0L
                        onProgress(DiarizationDownload.progressFor(plans, stepIdx, existing, 0L, "连接 ${candidate.name}…"))
                        try {
                            val allowResume = mirrorTag == null || mirrorTag == candidate.name
                            val res = fetchResumable(
                                candidate = candidate,
                                part = part,
                                allowResume = allowResume,
                                onProgress = { dl, total, speed, stage ->
                                    val label = if (speed.isNotBlank()) "$stage · $speed" else stage
                                    onProgress(DiarizationDownload.progressFor(plans, stepIdx, dl, total, label))
                                },
                                isCancelled = { job.isCancelled() }
                            )
                            if (res == Fetch.DONE) {
                                finished = true
                                mirrorTag = candidate.name
                                break
                            }
                            cancelled = true
                            break
                        } catch (t: Throwable) {
                            if (job.isCancelled()) {
                                cancelled = true
                                break
                            }
                            val code = (t as? HttpStatusException)?.code
                            if (code != null && !ModelDownloadSource.isRetryableHttpStatus(code)) throw t
                            failures += "${candidate.name}：${t.message ?: t.javaClass.simpleName}"
                        }
                    }

                    if (cancelled) break
                    if (!finished) {
                        throw IOException(
                            "${plan.label}下载失败：${failures.joinToString("；").ifBlank { "无可用镜像" }}"
                        )
                    }

                    if (target.exists() && !target.delete()) {
                        throw IOException("无法覆盖旧文件：${target.name}")
                    }
                    if (!part.renameTo(target)) {
                        throw IOException("重命名失败：${part.name}")
                    }

                    if (plan.expectedSha256.isNullOrBlank()) {
                        target.delete()
                        throw IOException("拒绝自动解压：${plan.label} 没有内置 SHA-256，请显式提供有效哈希")
                    }
                    onProgress(DiarizationDownload.progressFor(plans, stepIdx, target.length(), target.length(), "校验 SHA256…"))
                    val check = ModelDownloadSource.verifySha256(target, plan.expectedSha256)
                    if (!check.first) {
                        target.delete()
                        throw IOException(
                            "${plan.label} SHA256 校验失败：期望 ${plan.expectedSha256.orEmpty().take(12)}…，实际 ${check.second.take(12)}…"
                        )
                    }

                    if (plan.needsExtract) {
                        onProgress(DiarizationDownload.progressFor(plans, stepIdx, target.length(), target.length(), "解压中…"))
                        TarBz2.extract(target, dir)
                        target.delete()
                    }
                }

                if (cancelled) {
                    msg = "已取消下载（进度已保留，下次可续传）"
                } else {
                    val resolved = DiarizationModels.resolve(root)
                    ok = resolved != null
                    msg = if (ok) "说话人分离模型已就绪（Pyannote + 3D-Speaker）" else "下载完成但未检测到完整模型文件"
                }
            } catch (t: Throwable) {
                msg = if (job.isCancelled()) {
                    "已取消下载（进度已保留，下次可续传）"
                } else {
                    t.message ?: t.javaClass.simpleName
                }
            }
            onDone(ok, msg)
        }
    }

    companion object {
        /** 兼容旧代码：等价于 [GITHUB_BASE]，只作为「首选直连」地址。 */
        const val BASE = GITHUB_BASE
    }
}

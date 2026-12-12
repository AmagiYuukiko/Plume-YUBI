package com.yg.frenchasr.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.yg.frenchasr.R
import com.yg.frenchasr.cloud.ModelImporter
import com.yg.frenchasr.core.DeviceReport
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelFit
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.PackFitResult
import com.yg.frenchasr.core.Ui
import com.yg.frenchasr.core.YubiPack
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 离线模型包直开导入 + 本机性能体检弹窗控制器。
 *
 * 严格遵守项目令牌规则：颜色、字号与间距全部来自 `R.color.*` / `R.dimen.*` / `Ui.*`。
 */
class ModelImportController(
    private val activity: Activity,
    private val importer: ModelImporter,
    private val onImported: (YubiPack.ImportResult) -> Unit,
    private val onRequestPickFile: () -> Unit,
    private val onToast: (String) -> Unit
) {

    private val pendingQueue = ArrayDeque<Uri>()
    private val released = AtomicBoolean(false)
    private var busy = false
    private var activeDialog: AlertDialog? = null
    private var activeJob: ModelImporter.ImportJob? = null
    private var prepareCancel: AtomicBoolean? = null

    /** 接收单个或多个待导入 URI（来自系统「用语笔打开 / 分享到语笔」或 App 内多选文件） */
    fun enqueueUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        for (u in uris) {
            pendingQueue.addLast(u)
        }
        if (!busy) {
            processNext()
        }
    }

    /** 释放弹窗并取消进行中的导入任务（供 Activity.onDestroy 调用） */
    fun dismiss() {
        released.set(true)
        pendingQueue.clear()
        prepareCancel?.set(true)
        prepareCancel = null
        activeJob?.cancel()
        activeJob = null
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
        busy = false
    }

    private fun processNext() {
        val next = pendingQueue.pollFirst()
        if (next == null) {
            busy = false
            return
        }
        busy = true
        prepareSingleUri(next)
    }

    private fun prepareSingleUri(uri: Uri) {
        val cancelled = AtomicBoolean(false)
        prepareCancel = cancelled

        val (box, pb, tvStatus) = buildProgressView("正在读取离线模型包并检测手机适配度…")
        val dlg = AlertDialog.Builder(activity)
            .setTitle("准备导入模型包")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ ->
                cancelled.set(true)
                activeDialog = null
                processNext()
            }
            .create()
        activeDialog = dlg
        dlg.show()

        Thread({
            try {
                val prepared = importer.prepareFromUri(
                    uri = uri,
                    isCancelled = { cancelled.get() },
                    onCopyProgress = { copied, total ->
                        activity.runOnUiThread {
                            if (cancelled.get()) return@runOnUiThread
                            if (total > 0) {
                                pb.isIndeterminate = false
                                pb.progress = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                tvStatus.text = "正在读取文件… ${Fmt.mb(copied)} / ${Fmt.mb(total)}"
                            } else {
                                pb.isIndeterminate = true
                                tvStatus.text = "正在读取文件… ${Fmt.mb(copied)}"
                            }
                        }
                    }
                )
                activity.runOnUiThread {
                    runCatching { dlg.dismiss() }
                    if (activeDialog === dlg) activeDialog = null
                    if (released.get() || cancelled.get() || activity.isFinishing || activity.isDestroyed) {
                        prepared.cleanup()
                        if (!released.get()) processNext()
                        return@runOnUiThread
                    }
                    showConfirmDialog(prepared)
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    runCatching { dlg.dismiss() }
                    if (activeDialog === dlg) activeDialog = null
                    if (!released.get() && !activity.isFinishing && !activity.isDestroyed) {
                        if (!cancelled.get()) {
                            onToast("无法读取离线包：${t.message ?: "未知错误"}")
                        }
                        processNext()
                    }
                }
            }
        }, "yubipack-prepare").start()
    }

    private fun showConfirmDialog(prepared: ModelImporter.PreparedImport) {
        val info = prepared.inspection
        val fit = prepared.fitResult

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 14, 20, 8)
        }

        val tvPack = TextView(activity).apply {
            text = "${info.packName}\n文件大小：${Fmt.mb(prepared.sizeBytes)}" +
                if (info.description.isNotBlank()) "\n${info.description}" else ""
            setTextColor(Ui.color(activity, R.color.text_primary))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
        }
        body.addView(tvPack)

        if (info.entries.isNotEmpty()) {
            val entriesText = buildString {
                append("\n包含模型（共 ${info.entries.size} 项）：")
                for (e in info.entries) {
                    val kindName = if (e.kind == "mt") "离线翻译" else "语音识别"
                    append("\n• [$kindName] ${e.label}")
                    if (e.unpackedMb > 0) append("（约 ${e.unpackedMb} MB）")
                }
            }
            val tvEntries = TextView(activity).apply {
                text = entriesText
                setTextColor(Ui.color(activity, R.color.text_secondary))
                Ui.textSize(this, R.dimen.fs_caption)
                setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
            }
            body.addView(tvEntries)
        }

        // 本机性能体检与适配提示
        val fitColorRes = when (fit.severity) {
            PackFitResult.Severity.OK -> R.color.status_ready
            PackFitResult.Severity.WARN -> R.color.status_loading
            PackFitResult.Severity.BLOCK -> R.color.status_warning
        }
        val fitPrefix = when (fit.severity) {
            PackFitResult.Severity.OK -> "本机适配良好："
            PackFitResult.Severity.WARN -> "性能提醒："
            PackFitResult.Severity.BLOCK -> "无法导入："
        }
        val nonCommercialNote = if (info.manifest?.commercialSafe == false) {
            "\n注意：此离线包标注为非商用测试包（仅限个人研究，请勿商用分发）。"
        } else ""
        val tvFit = TextView(activity).apply {
            text = "\n$fitPrefix${fit.message}$nonCommercialNote"
            setTextColor(Ui.color(activity, fitColorRes))
            Ui.textSize(this, R.dimen.fs_caption)
            setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
        }
        body.addView(tvFit)

        val builder = AlertDialog.Builder(activity)
            .setTitle(if (fit.canImport) "确认导入离线模型包" else "离线包预检未通过")
            .setView(body)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ ->
                prepared.cleanup()
                activeDialog = null
                processNext()
            }

        if (fit.canImport) {
            val confirmLabel = if (fit.severity == PackFitResult.Severity.WARN) "仍要导入" else "立即导入"
            builder.setPositiveButton(confirmLabel) { _, _ ->
                activeDialog = null
                runExtraction(prepared)
            }
        }

        val dlg = builder.create()
        activeDialog = dlg
        dlg.show()
    }

    private fun runExtraction(prepared: ModelImporter.PreparedImport) {
        val (box, pb, tvStatus) = buildProgressView("正在解压并校验模型文件…")
        pb.isIndeterminate = false

        val dlg = AlertDialog.Builder(activity)
            .setTitle("正在导入「${prepared.inspection.packName}」")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ ->
                activeJob?.cancel()
            }
            .create()
        activeDialog = dlg
        dlg.show()

        activeJob = importer.importPrepared(
            prepared = prepared,
            onProgress = { done, total, stage ->
                activity.runOnUiThread {
                    if (total > 0) {
                        val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                        pb.isIndeterminate = false
                        pb.progress = pct
                        tvStatus.text = "$stage  $pct%（${Fmt.mb(done)} / ${Fmt.mb(total)}）"
                    } else {
                        pb.isIndeterminate = true
                        tvStatus.text = stage
                    }
                }
            },
            onDone = { result ->
                activity.runOnUiThread {
                    activeJob = null
                    runCatching { dlg.dismiss() }
                    if (activeDialog === dlg) activeDialog = null
                    if (released.get() || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (result.ok) {
                        onImported(result)
                    } else {
                        onToast("导入未完成：${result.message}")
                    }
                    processNext()
                }
            }
        )
    }

    /** 弹出「本机性能体检 & 推荐离线包」详情卡，支持一键复制推荐包名与一键选包导入 */
    fun showDeviceHealthDialog(report: DeviceReport) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 14, 20, 10)
        }

        val headerText = buildString {
            append("设备：${report.specs.deviceModel.ifBlank { "Android 手机" }}\n")
            append("检测摘要：${report.summaryLine()}\n")
            append("推荐推理线程：${report.recommendedThreads} 线程\n\n")
            append("【网盘首选推荐包】\n")
            append("${report.recommendedPack.fileName}\n")
            append("推荐理由：${report.recommendedPack.reason}")
            if (!report.recommendedPack.altFileName.isNullOrBlank()) {
                append("\n备选包：${report.recommendedPack.altFileName}")
            }
            if (report.warnings.isNotEmpty()) {
                append("\n\n【注意事项】")
                for (w in report.warnings) {
                    append("\n• $w")
                }
            }
        }
        val tvSummary = TextView(activity).apply {
            text = headerText
            setTextColor(Ui.color(activity, R.color.text_primary))
            Ui.textSize(this, R.dimen.fs_body_s)
            setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
        }
        box.addView(tvSummary)

        val fitLines = buildString {
            append("\n【各离线模型适配度】")
            for (spec in ModelSpecs.all) {
                val info = report.fitOf(spec.id) ?: continue
                val icon = when (info.fit) {
                    ModelFit.RECOMMENDED -> "★"
                    ModelFit.COMPATIBLE -> "✓"
                    ModelFit.TIGHT -> "!"
                    ModelFit.NOT_RECOMMENDED -> "✕"
                }
                append("\n$icon ${spec.short}（${info.fit.badge}）：${info.reason}")
            }
            append("\n\n【国内网盘文件在哪找？】")
            append("\n• 夸克网盘：Download / QuarkDownloads")
            append("\n• 百度网盘：BaiduNetdisk")
            append("\n• 微信下载：Download / WeiXin")
            append("\n提示：网盘下载 .yubipack 后无需解压，可直接点文件选「用语笔打开」或点下方按钮导入。")
        }
        val tvDetail = TextView(activity).apply {
            text = fitLines
            setTextColor(Ui.color(activity, R.color.text_secondary))
            Ui.textSize(this, R.dimen.fs_caption)
            setLineSpacing(Ui.dp(activity, 3f).toFloat(), 1f)
        }
        box.addView(tvDetail)

        val scroller = ScrollView(activity).apply {
            addView(box)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.56f).toInt()
            )
        }

        AlertDialog.Builder(activity)
            .setTitle("本机性能体检 · ${report.tier.label}")
            .setView(scroller)
            .setPositiveButton("导入离线包") { _, _ -> onRequestPickFile() }
            .setNeutralButton("复制推荐包名") { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("yubipack", report.recommendedPack.fileName))
                onToast("已复制：${report.recommendedPack.fileName}")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun buildProgressView(initialText: String): Triple<LinearLayout, ProgressBar, TextView> {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            Ui.pad(this, 20, 16, 20, 8)
        }
        val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dim(activity, R.dimen.meter_h)
            )
        }
        val tv = TextView(activity).apply {
            text = initialText
            setTextColor(Ui.color(activity, R.color.text_secondary))
            Ui.textSize(this, R.dimen.fs_caption)
            setPadding(0, Ui.dim(activity, R.dimen.space_2), 0, 0)
        }
        box.addView(pb)
        box.addView(tv)
        return Triple(box, pb, tv)
    }
}

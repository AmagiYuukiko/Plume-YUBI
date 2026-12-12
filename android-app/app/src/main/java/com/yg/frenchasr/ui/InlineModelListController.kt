package com.yg.frenchasr.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.yg.frenchasr.R
import com.yg.frenchasr.cloud.ModelManager
import com.yg.frenchasr.core.AsrSettings
import com.yg.frenchasr.core.DeviceProbe
import com.yg.frenchasr.core.DeviceReport
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelFit
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.Ui
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 侧边工作栏二级页「模型与输入」中的内联本地模型列表（对照图 4）：
 *  - 使用中置顶，1.5dp 黑曜石描边 + 绿点；
 *  - 未安装项显示下载图标，高内存模型（≥3GB）显示浅红警告胶囊；
 *  - 支持行内进度条、断点续传/取消、点击切换模型、展开详情与删除。
 */
class InlineModelListController(
    private val activity: Activity,
    private val container: LinearLayout,
    private val models: ModelManager,
    private val settings: () -> AsrSettings,
    private val onUseModel: (ModelSpec) -> Unit,
    private val onReloadCurrent: () -> Unit,
    private val onInstalledChanged: () -> Unit,
    private val onToast: (String) -> Unit
) {

    private data class ActiveDownload(
        val job: ModelManager.Job,
        val cancelRequested: AtomicBoolean = AtomicBoolean(false),
        var progressPct: Int = 0,
        var statusLine: String = "准备下载…"
    )

    private val activeDownloads = HashMap<String, ActiveDownload>()
    private val expandedIds = HashSet<String>()
    private val progressHolders = HashMap<String, Pair<ProgressBar, TextView>>()
    private var lastReport: DeviceReport? = null

    fun refresh() {
        container.removeAllViews()
        progressHolders.clear()
        lastReport = DeviceProbe.probe(activity, models.root)
        val current = settings()
        val ordered = ModelSpecs.all.sortedWith(
            compareBy(
                { if (it.id == current.modelId) 0 else 1 },
                { if (it.resolve(models.root) != null) 0 else 1 }
            )
        )
        val inflater = LayoutInflater.from(activity)
        for (spec in ordered) {
            val view = inflater.inflate(R.layout.item_model_card, container, false)
            bindCard(view, spec, current)
            container.addView(view)
        }
    }

    private fun displayTitle(spec: ModelSpec): String = when (spec.id) {
        "canary-180m" -> "Canary-180M"
        "whisper-turbo" -> "Whisper-Large-v3"
        "qwen3-asr" -> "Qwen3-ASR"
        "cohere-2b" -> "Cohere-Transcribe"
        "zipformer-stream" -> "Zipformer-流式"
        else -> spec.short
    }

    private fun compactSize(bytesOrMb: Long, isBytes: Boolean): String {
        val mb = if (isBytes) bytesOrMb / 1048576.0 else bytesOrMb.toDouble()
        return if (mb >= 1000.0) String.format(java.util.Locale.US, "%.1fGB", mb / 1024.0)
        else String.format(java.util.Locale.US, "%.0fMB", mb)
    }

    private fun bindCard(view: View, spec: ModelSpec, current: AsrSettings) {
        val root = view.findViewById<LinearLayout>(R.id.modelCardRoot)
        val tvName = view.findViewById<TextView>(R.id.tvModelName)
        val dotActive = view.findViewById<View>(R.id.dotModelActive)
        val tvMeta = view.findViewById<TextView>(R.id.tvModelMeta)
        val tvWarnBadge = view.findViewById<TextView>(R.id.tvModelWarnBadge)
        val btnAction = view.findViewById<ImageButton>(R.id.btnModelAction)
        val boxProgress = view.findViewById<LinearLayout>(R.id.boxModelProgress)
        val pbDl = view.findViewById<ProgressBar>(R.id.pbModelDl)
        val tvDlStatus = view.findViewById<TextView>(R.id.tvModelDlStatus)
        val boxDetail = view.findViewById<LinearLayout>(R.id.boxModelDetail)
        val tvTagline = view.findViewById<TextView>(R.id.tvModelTagline)
        val tvDetailMeta = view.findViewById<TextView>(R.id.tvModelDetailMeta)
        val btnUseOrReload = view.findViewById<TextView>(R.id.btnModelUseOrReload)
        val btnDelete = view.findViewById<TextView>(R.id.btnModelDelete)

        val st = models.status(spec)
        val isCurrent = spec.id == current.modelId
        val isReady = st.state == ModelManager.State.READY
        val dl = activeDownloads[spec.id]
        val isHighRam = spec.ramMb >= 3000

        tvName.text = displayTitle(spec)
        root.setBackgroundResource(if (isCurrent) R.drawable.bg_card_model_active else R.drawable.bg_card_surface)
        dotActive.visibility = if (isCurrent) View.VISIBLE else View.GONE
        dotActive.setBackgroundResource(if (isReady) R.drawable.bg_dot_ready else R.drawable.bg_dot_loading)

        // 副标题与本机性能适配标签
        val fitInfo = lastReport?.fitOf(spec.id)
        val fitTag = fitInfo?.let {
            when (it.fit) {
                ModelFit.RECOMMENDED -> "本机推荐"
                ModelFit.TIGHT -> "内存偏紧"
                ModelFit.NOT_RECOMMENDED -> "不建议"
                ModelFit.COMPATIBLE -> null
            }
        }
        val sizeStr = if (isReady && st.bytes > 0) compactSize(st.bytes, isBytes = true) else compactSize(spec.packedMb.toLong(), isBytes = false)
        when {
            dl != null -> {
                tvMeta.text = "下载中…"
                tvWarnBadge.visibility = View.GONE
            }
            isCurrent && isReady -> {
                tvMeta.text = "当前 · $sizeStr"
                tvWarnBadge.visibility = View.GONE
            }
            isReady -> {
                tvMeta.text = if (fitTag == "本机推荐") "已就绪 · $sizeStr · 推荐" else "已就绪 · $sizeStr"
                tvWarnBadge.visibility = View.GONE
            }
            st.state == ModelManager.State.PARTIAL -> {
                tvMeta.text = "未完成 · 可续传"
                if (isHighRam || fitInfo?.fit == ModelFit.NOT_RECOMMENDED) {
                    tvWarnBadge.text = fitTag ?: "高内存"
                    tvWarnBadge.visibility = View.VISIBLE
                } else {
                    tvWarnBadge.visibility = View.GONE
                }
            }
            else -> {
                if (fitInfo?.fit == ModelFit.NOT_RECOMMENDED || fitInfo?.fit == ModelFit.TIGHT || isHighRam) {
                    tvMeta.text = "未安装 · $sizeStr"
                    tvWarnBadge.text = fitTag ?: "高内存"
                    tvWarnBadge.visibility = View.VISIBLE
                } else {
                    tvMeta.text = if (fitTag != null) "未安装 · $sizeStr · $fitTag" else "未安装 · $sizeStr"
                    tvWarnBadge.visibility = View.GONE
                }
            }
        }

        // 右侧下载/取消按钮
        if (dl != null) {
            btnAction.visibility = View.VISIBLE
            btnAction.setImageResource(R.drawable.ic_close)
            btnAction.contentDescription = "取消下载"
            btnAction.setOnClickListener { cancelDownload(spec) }
            boxProgress.visibility = View.VISIBLE
            pbDl.progress = dl.progressPct
            tvDlStatus.text = dl.statusLine
            progressHolders[spec.id] = pbDl to tvDlStatus
        } else if (!isReady) {
            btnAction.visibility = View.VISIBLE
            btnAction.setImageResource(R.drawable.ic_download)
            btnAction.contentDescription = "下载 ${spec.short}"
            btnAction.setOnClickListener { startDownload(spec) }
            boxProgress.visibility = View.GONE
        } else {
            btnAction.visibility = View.GONE
            boxProgress.visibility = View.GONE
        }

        // 详情区内容
        val expanded = spec.id in expandedIds
        boxDetail.visibility = if (expanded) View.VISIBLE else View.GONE
        tvTagline.text = spec.tagline
        tvDetailMeta.text = "${spec.summaryText()} · ${spec.abilityText()}"

        if (isReady) {
            btnUseOrReload.text = if (isCurrent) "重新加载" else "切换到此模型"
            btnUseOrReload.setOnClickListener {
                expandedIds.remove(spec.id)
                if (isCurrent) onReloadCurrent() else onUseModel(spec)
                refresh()
            }
            btnDelete.visibility = View.VISIBLE
            btnDelete.setOnClickListener { confirmDelete(spec) }
        } else {
            btnUseOrReload.text = when {
                dl != null -> "取消下载"
                st.state == ModelManager.State.PARTIAL -> "继续下载"
                else -> "下载 (${compactSize(spec.packedMb.toLong(), isBytes = false)})"
            }
            btnUseOrReload.setOnClickListener {
                if (dl != null) cancelDownload(spec) else startDownload(spec)
            }
            btnDelete.visibility = if (st.state == ModelManager.State.PARTIAL && dl == null) View.VISIBLE else View.GONE
            btnDelete.setOnClickListener { confirmDelete(spec) }
        }

        // 点击卡片：已就绪且非当前 → 一键切换；当前或未安装 → 展开/收起详情
        root.setOnClickListener {
            if (isReady && !isCurrent && !expanded) {
                onUseModel(spec)
                refresh()
            } else {
                if (expanded) expandedIds.remove(spec.id) else expandedIds.add(spec.id)
                refresh()
            }
        }
        root.setOnLongClickListener {
            if (expanded) expandedIds.remove(spec.id) else expandedIds.add(spec.id)
            refresh()
            true
        }
    }

    private fun startDownload(spec: ModelSpec) {
        if (activeDownloads.containsKey(spec.id)) return
        val cancelFlag = AtomicBoolean(false)
        lateinit var holder: ActiveDownload
        val job = models.download(
            spec,
            onProgress = { done, total, speed, stage ->
                activity.runOnUiThread {
                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                    val line = "$stage $pct% · ${Fmt.mb(done)} / ${if (total > 0) Fmt.mb(total) else "?"} · $speed"
                    holder.progressPct = pct
                    holder.statusLine = line
                    progressHolders[spec.id]?.let { (pb, tv) ->
                        pb.progress = pct
                        tv.text = line
                    }
                }
            },
            onDone = { ok, msg ->
                activity.runOnUiThread {
                    val cancelled = cancelFlag.getAndSet(false)
                    activeDownloads.remove(spec.id)
                    refresh()
                    onInstalledChanged()
                    when {
                        cancelled -> onToast("已暂停 ${spec.short} 下载（已保留进度，可续传）")
                        ok -> onToast("${spec.short} 已就绪，点击卡片即可切换")
                        else -> onToast("${spec.short} 下载失败：$msg")
                    }
                }
            }
        )
        holder = ActiveDownload(job = job, cancelRequested = cancelFlag)
        activeDownloads[spec.id] = holder
        refresh()
        job.start()
    }

    private fun cancelDownload(spec: ModelSpec) {
        val dl = activeDownloads.remove(spec.id) ?: return
        dl.cancelRequested.set(true)
        dl.job.cancel()
        refresh()
    }

    private fun confirmDelete(spec: ModelSpec) {
        AlertDialog.Builder(activity)
            .setTitle("删除模型")
            .setMessage("确定删除本地模型「${displayTitle(spec)}」？删除后需要重新下载才能使用。")
            .setPositiveButton("删除") { _, _ ->
                models.delete(spec)
                expandedIds.remove(spec.id)
                refresh()
                onInstalledChanged()
                onToast("已删除 ${spec.short}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun cancelAll() {
        for ((_, dl) in activeDownloads) {
            dl.cancelRequested.set(true)
            dl.job.cancel()
        }
        activeDownloads.clear()
    }
}

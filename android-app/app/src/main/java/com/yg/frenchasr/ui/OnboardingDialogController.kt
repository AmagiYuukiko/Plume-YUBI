package com.yg.frenchasr.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.yg.frenchasr.R
import com.yg.frenchasr.cloud.ModelManager
import com.yg.frenchasr.core.DeviceProbe
import com.yg.frenchasr.core.DeviceReport
import com.yg.frenchasr.core.Fmt
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.OnboardingFlow
import com.yg.frenchasr.core.OnboardingPreset
import com.yg.frenchasr.core.OnboardingStep
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首次启动三步引导的对话框控制器（Wave 1 / P0-8）。
 *
 * 三步：① 选起手模型 → 下载/加载 → ② 用内置示例试跑 → ③ 交给用户开始说话。
 * 下载/解压完全复用 [ModelManager.download]（Range 续传 + `.part` + 解压），
 * 与 [InlineModelListController] 用同一套「任务句柄 + AtomicBoolean 取消标记」写法，
 * 区别是这里同时只允许一个下载任务，并且下载完成后自动接一次模型加载。
 *
 * 线程约定：所有 View 操作都在主线程；[ModelManager.download] 的回调统一切回 UI 线程。
 * 生命周期：[dismiss] 只收尾不回调 [onComplete]，可安全用于 `Activity.onDestroy()`。
 */
class OnboardingDialogController(
    private val activity: Activity,
    private val models: ModelManager,
    private val onApplyPresetAndLoad: (preset: OnboardingPreset, onLoaded: (Boolean) -> Unit) -> Unit,
    private val onRunSample: () -> Unit,
    private val onStartSpeaking: () -> Unit,
    private val onComplete: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onImportPackClick: (() -> Unit)? = null
) {

    /** 一次进行中的下载：job 在 download() 返回后回填，回调通过身份比较判断是否仍有效 */
    private class DownloadHandle(
        val preset: OnboardingPreset,
        val spec: ModelSpec
    ) {
        val cancelRequested = AtomicBoolean(false)
        var job: ModelManager.Job? = null
        var pct: Int = 0
    }

    /** 中途暂停的进度：换预设再换回来时还能显示「已保留进度」 */
    private data class Paused(val pct: Int, val note: String)

    /** dialog_onboarding.xml 的视图索引，避免每次回调都 findViewById */
    private class Views(root: View) {
        val tvStep: TextView = root.findViewById(R.id.tvOnboardStep)
        val btnSkip: Button = root.findViewById(R.id.btnOnboardSkip)

        val boxDownload: LinearLayout = root.findViewById(R.id.boxStepDownload)
        val tvDeviceTip: TextView = root.findViewById(R.id.tvOnboardDeviceTip)
        val boxSample: LinearLayout = root.findViewById(R.id.boxStepSample)
        val boxSpeak: LinearLayout = root.findViewById(R.id.boxStepSpeak)

        val cardLight: View = root.findViewById(R.id.cardPresetLight)
        val cardBilingual: View = root.findViewById(R.id.cardPresetBilingual)
        val dotLight: View = root.findViewById(R.id.dotPresetLight)
        val dotBilingual: View = root.findViewById(R.id.dotPresetBilingual)
        val tvLightTitle: TextView = root.findViewById(R.id.tvPresetLightTitle)
        val tvLightBadge: TextView = root.findViewById(R.id.tvPresetLightBadge)
        val tvLightSubtitle: TextView = root.findViewById(R.id.tvPresetLightSubtitle)
        val tvBiTitle: TextView = root.findViewById(R.id.tvPresetBilingualTitle)
        val tvBiBadge: TextView = root.findViewById(R.id.tvPresetBilingualBadge)
        val tvBiSubtitle: TextView = root.findViewById(R.id.tvPresetBilingualSubtitle)

        val boxProgress: LinearLayout = root.findViewById(R.id.boxOnboardProgress)
        val pbDl: ProgressBar = root.findViewById(R.id.pbOnboardDl)
        val tvDlStatus: TextView = root.findViewById(R.id.tvOnboardDlStatus)
        val btnDownload: Button = root.findViewById(R.id.btnOnboardDownload)
        val btnImportPack: Button = root.findViewById(R.id.btnOnboardImportPack)

        val btnRunSample: Button = root.findViewById(R.id.btnOnboardRunSample)
        val btnNextSpeak: Button = root.findViewById(R.id.btnOnboardNextSpeak)
        val btnStartSpeak: Button = root.findViewById(R.id.btnOnboardStartSpeak)
        val btnFinish: Button = root.findViewById(R.id.btnOnboardFinish)
    }

    private var dialog: AlertDialog? = null
    private var views: Views? = null

    private var selectedPreset: OnboardingPreset = OnboardingPreset.LIGHTWEIGHT_FR
    private var activeDownload: DownloadHandle? = null
    private var loading = false
    private val paused = HashMap<String, Paused>()

    val isShowing: Boolean get() = dialog?.isShowing == true

    /** 弹出引导；[initialHasReadyModel] 为 true 时直接从「试跑示例」开始 */
    fun show(initialHasReadyModel: Boolean = false) {
        if (dialog?.isShowing == true) return

        val report: DeviceReport = DeviceProbe.probe(activity, models.root)
        selectedPreset = report.recommendedPreset
        activeDownload = null
        loading = false

        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_onboarding, null, false)
        val v = Views(view)
        views = v

        v.tvDeviceTip.text = "本机体检：${report.summaryLine()}\n网盘建议导入「${report.recommendedPack.fileName}」"
        bindPresetCopy(v)
        bindActions(v)
        updateStep(OnboardingFlow.initialStep(initialHasReadyModel))
        renderSelection(v)
        renderIdleState(v)

        val d = AlertDialog.Builder(activity)
            .setView(view)
            .setCancelable(false)
            .create()
        d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener {
            if (dialog === d) {
                dialog = null
                views = null
            }
        }
        dialog = d
        d.show()
        // 暖白纸感对话框留出左右呼吸位（背景圆角由 AppDialogTheme 的 bg_dialog 提供）
        val metrics = activity.resources.displayMetrics
        d.window?.setLayout(
            (metrics.widthPixels * DIALOG_WIDTH_RATIO).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // 横屏或超大字号下内容可能超出屏幕：给滚动容器一个上限，保证底部按钮始终滑得到
        view.post {
            val maxH = (metrics.heightPixels * DIALOG_MAX_HEIGHT_RATIO).toInt()
            if (view.height > maxH) {
                view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH)
            }
        }
    }

    /** 导入离线包成功后，若引导框正停在第 1 步，直接跳进第 2 步「试跑示例」 */
    fun advanceToSampleIfShowing() {
        if (!isShowing) return
        cancelActiveDownload()
        loading = false
        updateStep(OnboardingStep.TRY_SAMPLE)
    }

    /** 只收起，不写「已完成」（Activity 销毁时调用是安全的） */
    fun dismiss() {
        cancelActiveDownload()
        loading = false
        val d = dialog
        dialog = null
        views = null
        runCatching { d?.dismiss() }
    }

    // ───── 视图绑定 ─────

    private fun bindPresetCopy(v: Views) {
        v.tvLightTitle.text = OnboardingPreset.LIGHTWEIGHT_FR.title
        v.tvLightBadge.text = OnboardingPreset.LIGHTWEIGHT_FR.badge
        v.tvLightSubtitle.text = OnboardingPreset.LIGHTWEIGHT_FR.subtitle
        v.tvBiTitle.text = OnboardingPreset.BILINGUAL_ZH_FR.title
        v.tvBiBadge.text = OnboardingPreset.BILINGUAL_ZH_FR.badge
        v.tvBiSubtitle.text = OnboardingPreset.BILINGUAL_ZH_FR.subtitle
    }

    private fun bindActions(v: Views) {
        v.cardLight.setOnClickListener { selectPreset(OnboardingPreset.LIGHTWEIGHT_FR) }
        v.cardBilingual.setOnClickListener { selectPreset(OnboardingPreset.BILINGUAL_ZH_FR) }

        v.btnDownload.setOnClickListener { onDownloadButton() }
        v.btnImportPack.visibility = if (onImportPackClick != null) View.VISIBLE else View.GONE
        v.btnImportPack.setOnClickListener {
            cancelActiveDownload()
            onImportPackClick?.invoke()
        }

        v.btnSkip.setOnClickListener {
            cancelActiveDownload()
            finishAndDismiss()
        }

        // 第 2 步：试跑内置示例即算走完引导，语音示例播完用户再自己按麦克风
        v.btnRunSample.setOnClickListener {
            finishAndDismiss()
            onRunSample()
            onToast("正在播放内置法语示例，完成后轻按底部麦克风即可开始说话")
        }
        v.btnNextSpeak.setOnClickListener { updateStep(OnboardingStep.START_SPEAKING) }

        // 第 3 步：开始说话 / 稍后再试
        v.btnStartSpeak.setOnClickListener {
            finishAndDismiss()
            onStartSpeaking()
        }
        v.btnFinish.setOnClickListener { finishAndDismiss() }
    }

    // ───── 步骤与选中态 ─────

    private fun updateStep(next: OnboardingStep) {
        val v = views ?: return
        v.tvStep.text = "${OnboardingFlow.stepNumber(next)} / ${OnboardingFlow.TOTAL_STEPS}"
        v.boxDownload.visibility = if (next == OnboardingStep.DOWNLOAD_MODEL) View.VISIBLE else View.GONE
        v.boxSample.visibility = if (next == OnboardingStep.TRY_SAMPLE) View.VISIBLE else View.GONE
        v.boxSpeak.visibility = if (next == OnboardingStep.START_SPEAKING) View.VISIBLE else View.GONE
    }

    private fun renderSelection(v: Views) {
        val light = selectedPreset == OnboardingPreset.LIGHTWEIGHT_FR
        v.cardLight.setBackgroundResource(
            if (light) R.drawable.bg_card_model_active else R.drawable.bg_card_surface
        )
        v.cardBilingual.setBackgroundResource(
            if (light) R.drawable.bg_card_surface else R.drawable.bg_card_model_active
        )
        v.dotLight.visibility = if (light) View.VISIBLE else View.GONE
        v.dotBilingual.visibility = if (light) View.GONE else View.VISIBLE
    }

    /** 空闲态：按当前预设的本地状态决定按钮文案与进度区内容 */
    private fun renderIdleState(v: Views) {
        if (activeDownload != null || loading) return
        val spec = ModelSpecs.byId(selectedPreset.modelId)
        val state = models.status(spec).state
        val pausedInfo = paused[spec.id]
        when {
            pausedInfo != null -> {
                v.boxProgress.visibility = View.VISIBLE
                v.pbDl.progress = pausedInfo.pct
                v.tvDlStatus.text = pausedInfo.note
                v.btnDownload.text = "继续下载"
                v.btnDownload.isEnabled = true
            }
            state == ModelManager.State.READY -> {
                v.boxProgress.visibility = View.VISIBLE
                v.pbDl.progress = 100
                v.tvDlStatus.text = "模型已在这台手机上，可直接启用"
                v.btnDownload.text = "使用这个模型"
                v.btnDownload.isEnabled = true
            }
            state == ModelManager.State.PARTIAL -> {
                v.boxProgress.visibility = View.GONE
                v.pbDl.progress = 0
                v.tvDlStatus.text = ""
                v.btnDownload.text = "继续下载"
                v.btnDownload.isEnabled = true
            }
            else -> {
                v.boxProgress.visibility = View.GONE
                v.pbDl.progress = 0
                v.tvDlStatus.text = ""
                v.btnDownload.text = "下载并启用"
                v.btnDownload.isEnabled = true
            }
        }
    }

    private fun selectPreset(preset: OnboardingPreset) {
        val v = views ?: return
        if (activeDownload != null || loading) return
        if (selectedPreset == preset) return
        selectedPreset = preset
        renderSelection(v)
        renderIdleState(v)
    }

    private fun setCardsEnabled(v: Views, enabled: Boolean) {
        v.cardLight.isEnabled = enabled
        v.cardBilingual.isEnabled = enabled
        val alpha = if (enabled) 1f else DISABLED_ALPHA
        v.cardLight.alpha = alpha
        v.cardBilingual.alpha = alpha
    }

    // ───── 第 1 步：下载 / 加载 ─────

    private fun onDownloadButton() {
        if (activeDownload != null) {
            cancelActiveDownload()
            return
        }
        if (loading) return
        val spec = ModelSpecs.byId(selectedPreset.modelId)
        if (models.status(spec).state == ModelManager.State.READY) {
            loadSelectedPreset()
        } else {
            startDownload(spec)
        }
    }

    private fun startDownload(spec: ModelSpec) {
        val v = views ?: return
        if (activeDownload != null) return

        val handle = DownloadHandle(preset = selectedPreset, spec = spec)
        activeDownload = handle
        paused.remove(spec.id)

        v.boxProgress.visibility = View.VISIBLE
        v.pbDl.progress = 0
        v.tvDlStatus.text = "准备下载…"
        v.btnDownload.text = "取消下载"
        v.btnDownload.isEnabled = true
        setCardsEnabled(v, false)

        handle.job = models.download(
            spec,
            onProgress = { done, total, speed, stage ->
                activity.runOnUiThread {
                    if (activeDownload !== handle) return@runOnUiThread
                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                    val line = if (total > 0) {
                        "$stage $pct% · ${Fmt.mb(done)} / ${Fmt.mb(total)}" +
                            if (speed.isNotBlank()) " · $speed" else ""
                    } else {
                        "$stage ${Fmt.mb(done)}" + if (speed.isNotBlank()) " · $speed" else ""
                    }
                    handle.pct = pct
                    val vv = views ?: return@runOnUiThread
                    vv.boxProgress.visibility = View.VISIBLE
                    vv.pbDl.progress = pct
                    vv.tvDlStatus.text = line
                }
            },
            onDone = { ok, msg ->
                activity.runOnUiThread { onDownloadDone(handle, ok, msg) }
            }
        )
        handle.job?.start()
    }

    private fun onDownloadDone(handle: DownloadHandle, ok: Boolean, msg: String) {
        val cancelled = handle.cancelRequested.getAndSet(false)
        if (activeDownload === handle) activeDownload = null
        val v = views ?: return
        if (dialog?.isShowing != true) return
        setCardsEnabled(v, true)

        when {
            cancelled -> {
                val note = PAUSED_NOTE
                paused[handle.spec.id] = Paused(handle.pct, note)
                v.boxProgress.visibility = View.VISIBLE
                v.pbDl.progress = handle.pct
                v.tvDlStatus.text = note
                v.btnDownload.text = "继续下载"
                v.btnDownload.isEnabled = true
            }
            ok -> {
                paused.remove(handle.spec.id)
                selectedPreset = handle.preset
                renderSelection(v)
                v.boxProgress.visibility = View.VISIBLE
                v.pbDl.progress = 100
                v.tvDlStatus.text = "下载完成"
                loadSelectedPreset()
            }
            else -> {
                v.btnDownload.text = "重试"
                v.btnDownload.isEnabled = true
                v.tvDlStatus.text = "下载失败：$msg"
                onToast("${handle.spec.short} 下载失败：$msg")
            }
        }
    }

    /** 取消/暂停：保留 `.part` 与进度，按钮变成「继续下载」（再次点击会走 Range 续传） */
    private fun cancelActiveDownload() {
        val handle = activeDownload ?: return
        activeDownload = null
        handle.cancelRequested.set(true)
        handle.job?.cancel()
        paused[handle.spec.id] = Paused(handle.pct, PAUSED_NOTE)

        val v = views ?: return
        setCardsEnabled(v, true)
        v.boxProgress.visibility = View.VISIBLE
        v.pbDl.progress = handle.pct
        v.tvDlStatus.text = PAUSED_NOTE
        v.btnDownload.text = "继续下载"
        v.btnDownload.isEnabled = true
    }

    private fun loadSelectedPreset() {
        val v = views ?: return
        if (loading) return
        val preset = selectedPreset
        loading = true

        v.boxProgress.visibility = View.VISIBLE
        v.pbDl.progress = 100
        v.tvDlStatus.text = "正在加载模型…"
        v.btnDownload.text = "正在加载模型…"
        v.btnDownload.isEnabled = false
        setCardsEnabled(v, false)

        onApplyPresetAndLoad(preset) { loaded ->
            activity.runOnUiThread {
                loading = false
                val vv = views ?: return@runOnUiThread
                setCardsEnabled(vv, true)
                if (loaded) {
                    paused.remove(ModelSpecs.byId(preset.modelId).id)
                    updateStep(OnboardingStep.TRY_SAMPLE)
                } else {
                    vv.btnDownload.text = "重试"
                    vv.btnDownload.isEnabled = true
                    vv.tvDlStatus.text = "模型加载失败，可重试或换一个预设"
                    onToast("模型加载失败，请重试或换一个预设")
                }
            }
        }
    }

    // ───── 收尾 ─────

    private fun finishAndDismiss() {
        cancelActiveDownload()
        loading = false
        val d = dialog
        dialog = null
        views = null
        runCatching { d?.dismiss() }
        onComplete()
    }

    private companion object {
        /** 对话框宽度占屏比例：两侧留出纸感呼吸位 */
        const val DIALOG_WIDTH_RATIO = 0.92f

        /** 滚动区最高占屏比例（超出就内部滚动，避免按钮被裁掉） */
        const val DIALOG_MAX_HEIGHT_RATIO = 0.86f

        /** 卡片在下载/加载期间降透明度表示不可点 */
        const val DISABLED_ALPHA = 0.55f

        const val PAUSED_NOTE = "已暂停（已保留进度，可续传）"
    }
}

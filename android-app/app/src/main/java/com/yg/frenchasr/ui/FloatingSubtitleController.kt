package com.yg.frenchasr.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.yg.frenchasr.core.OverlayReducer
import com.yg.frenchasr.core.OverlaySource
import com.yg.frenchasr.core.OverlayState
import com.yg.frenchasr.core.OverlayTheme
import com.yg.frenchasr.core.Ui
import kotlin.math.abs

/**
 * 全局实时同传悬浮字幕控制器（Plume 暖纸白 / 曜石磨砂黑双主题）。
 *
 * 特点：
 *  - 使用 `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE`，绝不抢占视频/会议/通话界面焦点；
 *  - 展开态展示最多 2 条双语字幕（上行原文、下行高亮译文）与实时推理草稿；
 *  - 收起态自动吸附左右屏边为极简呼吸胶囊，点一下即可展开；
 *  - 当系统内录被目标 App（如微信语音/运营商电话）静音拦截时，浮窗内直接展示一键切换外放麦克风横幅。
 */
class FloatingSubtitleController(
    private val ctx: Context,
    private val onToggleRecord: () -> Unit,
    private val onSwitchSource: (OverlaySource) -> Unit,
    private val onOpenApp: () -> Unit,
    private val onClosed: () -> Unit
) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop

    private var state = OverlayState()
    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // 展开态子视图
    private lateinit var expandedBox: LinearLayout
    private lateinit var pillBox: LinearLayout
    private lateinit var dotStatus: View
    private lateinit var pillDot: View
    private lateinit var tvPillText: TextView
    private lateinit var btnSource: TextView
    private lateinit var btnToggleRec: TextView
    private lateinit var btnTheme: TextView
    private lateinit var btnCollapse: TextView
    private lateinit var btnBackApp: TextView
    private lateinit var btnClose: TextView
    private lateinit var tvSilenceBanner: TextView
    private lateinit var subtitleContainer: LinearLayout
    private lateinit var tvEmpty: TextView
    private var pulseAnim: ObjectAnimator? = null

    val isShowing: Boolean get() = rootView != null && state.visible

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(ctx)

    fun show(initialRecording: Boolean, initialSource: OverlaySource) {
        if (!canDrawOverlays()) return
        state = OverlayReducer.onRecordingChanged(state.copy(visible = true), initialRecording, initialSource)
        if (rootView == null) {
            attachView()
        }
        render()
    }

    fun hide() {
        pulseAnim?.cancel()
        pulseAnim = null
        rootView?.let { v ->
            runCatching { wm.removeViewImmediate(v) }
        }
        rootView = null
        layoutParams = null
        state = state.copy(visible = false, collapsed = false)
    }

    fun updateRecording(recording: Boolean, source: OverlaySource) {
        state = OverlayReducer.onRecordingChanged(state, recording, source)
        if (isShowing) render()
    }

    fun updateDraft(text: String) {
        state = OverlayReducer.onDraft(state, text)
        if (isShowing) render()
    }

    fun addFinal(id: String, sourceText: String, langTag: String = "", translating: Boolean = false) {
        state = OverlayReducer.onFinal(state, id, sourceText, langTag, translating)
        if (isShowing) render()
    }

    fun updateTranslation(id: String, translation: String) {
        state = OverlayReducer.onTranslation(state, id, translation)
        if (isShowing) render()
    }

    fun markTranslationFailed(id: String) {
        state = OverlayReducer.onTranslationFailed(state, id)
        if (isShowing) render()
    }

    fun showSilenceWarning(hint: String) {
        state = OverlayReducer.onSilenceWarning(state, hint)
        if (isShowing) render()
    }

    fun clear() {
        state = OverlayReducer.clearTranscript(state)
        if (isShowing) render()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachView() {
        val dm = ctx.resources.displayMetrics
        val margin = Ui.dp(ctx, 12f)
        val expandedWidth = (dm.widthPixels - margin * 2).coerceAtMost(Ui.dp(ctx, 380f))

        val lp = WindowManager.LayoutParams(
            expandedWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - expandedWidth) / 2
            y = Ui.dp(ctx, 96f)
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            clipChildren = false
        }

        expandedBox = buildExpandedCard()
        pillBox = buildCollapsedPill()
        root.addView(expandedBox)
        root.addView(pillBox)

        // 支持整体拖拽（展开态拖动标题/空白区，收起态拖动胶囊并松手自动贴边）
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val dragListener = View.OnTouchListener { v, ev ->
            val p = layoutParams ?: return@OnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startX = p.x
                    startY = p.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - startRawX).toInt()
                    val dy = (ev.rawY - startRawY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = ctx.resources.displayMetrics
                        val pos = OverlayReducer.clampPosition(
                            x = startX + dx,
                            y = startY + dy,
                            viewWidth = root.width.coerceAtLeast(Ui.dp(ctx, 120f)),
                            viewHeight = root.height.coerceAtLeast(Ui.dp(ctx, 44f)),
                            screenWidth = metrics.widthPixels,
                            screenHeight = metrics.heightPixels,
                            marginPx = Ui.dp(ctx, 8f),
                            topInsetPx = Ui.dp(ctx, 28f)
                        )
                        p.x = pos.x
                        p.y = pos.y
                        runCatching { wm.updateViewLayout(root, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging && state.collapsed) {
                        snapPillToEdge()
                    } else if (!dragging && v === pillBox) {
                        state = OverlayReducer.toggleCollapsed(state)
                        updateWindowDimensions()
                        render()
                    }
                    true
                }
                else -> false
            }
        }
        expandedBox.setOnTouchListener(dragListener)
        pillBox.setOnTouchListener(dragListener)

        layoutParams = lp
        rootView = root
        wm.addView(root, lp)
    }

    private fun buildExpandedCard(): LinearLayout {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(ctx, 14f), Ui.dp(ctx, 10f), Ui.dp(ctx, 14f), Ui.dp(ctx, 12f))
            elevation = Ui.dp(ctx, 8f).toFloat()
        }

        // 顶部极简控制栏：呼吸状态点 + 声源切换 + 录制 + 主题 + 收起 + 回主屏 + 关闭
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        dotStatus = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 7f), Ui.dp(ctx, 7f)).apply {
                marginEnd = Ui.dp(ctx, 7f)
            }
        }
        header.addView(dotStatus)

        btnSource = makeMiniChip("麦克风") {
            val next = if (state.source == OverlaySource.SYSTEM) OverlaySource.MIC else OverlaySource.SYSTEM
            onSwitchSource(next)
        }
        header.addView(btnSource)

        btnToggleRec = makeMiniChip("开始") { onToggleRecord() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = Ui.dp(ctx, 6f)
        }
        header.addView(btnToggleRec)

        // 弹性占位
        header.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        btnTheme = makeIconButton("◐") {
            state = OverlayReducer.toggleTheme(state)
            render()
        }
        btnCollapse = makeIconButton("—") {
            state = OverlayReducer.toggleCollapsed(state)
            updateWindowDimensions()
            render()
            snapPillToEdge()
        }
        btnBackApp = makeIconButton("↗") { onOpenApp() }
        btnClose = makeIconButton("✕") {
            hide()
            onClosed()
        }

        header.addView(btnTheme)
        header.addView(btnCollapse)
        header.addView(btnBackApp)
        header.addView(btnClose)
        card.addView(header)

        // 系统内录被静音时的一键降级横幅
        tvSilenceBanner = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(ctx, 8f)
            }
            setPadding(Ui.dp(ctx, 10f), Ui.dp(ctx, 6f), Ui.dp(ctx, 10f), Ui.dp(ctx, 6f))
            textSize = 11.5f
            visibility = View.GONE
            setOnClickListener { onSwitchSource(OverlaySource.MIC) }
        }
        card.addView(tvSilenceBanner)

        // 双语字幕内容区
        subtitleContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(ctx, 8f)
            }
        }
        card.addView(subtitleContainer)

        tvEmpty = TextView(ctx).apply {
            text = "点「开始」或切「系统内录」即可实时同传字幕"
            textSize = 13f
            setPadding(0, Ui.dp(ctx, 4f), 0, Ui.dp(ctx, 2f))
        }
        subtitleContainer.addView(tvEmpty)

        return card
    }

    private fun buildCollapsedPill(): LinearLayout {
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(ctx, 12f), Ui.dp(ctx, 8f), Ui.dp(ctx, 14f), Ui.dp(ctx, 8f))
            elevation = Ui.dp(ctx, 6f).toFloat()
            visibility = View.GONE
        }
        pillDot = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 7f), Ui.dp(ctx, 7f)).apply {
                marginEnd = Ui.dp(ctx, 7f)
            }
        }
        tvPillText = TextView(ctx).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        pill.addView(pillDot)
        pill.addView(tvPillText)
        return pill
    }

    private fun makeMiniChip(label: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 11f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(Ui.dp(ctx, 9f), Ui.dp(ctx, 4f), Ui.dp(ctx, 9f), Ui.dp(ctx, 4f))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener { onClick() }
    }

    private fun makeIconButton(symbol: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = symbol
        textSize = 13f
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 28f), Ui.dp(ctx, 26f)).apply {
            marginStart = Ui.dp(ctx, 2f)
        }
        setOnClickListener { onClick() }
    }

    private fun updateWindowDimensions() {
        val root = rootView ?: return
        val lp = layoutParams ?: return
        val dm = ctx.resources.displayMetrics
        val margin = Ui.dp(ctx, 12f)
        if (state.collapsed) {
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            val expandedWidth = (dm.widthPixels - margin * 2).coerceAtMost(Ui.dp(ctx, 380f))
            lp.width = expandedWidth
            val clamped = OverlayReducer.clampPosition(
                x = lp.x,
                y = lp.y,
                viewWidth = expandedWidth,
                viewHeight = root.height.coerceAtLeast(Ui.dp(ctx, 120f)),
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                marginPx = margin,
                topInsetPx = Ui.dp(ctx, 28f)
            )
            lp.x = clamped.x
            lp.y = clamped.y
        }
        runCatching { wm.updateViewLayout(root, lp) }
    }

    private fun snapPillToEdge() {
        val root = rootView ?: return
        val lp = layoutParams ?: return
        root.post {
            val dm = ctx.resources.displayMetrics
            val snapped = OverlayReducer.snapToEdge(
                x = lp.x,
                y = lp.y,
                viewWidth = root.width.coerceAtLeast(Ui.dp(ctx, 110f)),
                viewHeight = root.height.coerceAtLeast(Ui.dp(ctx, 36f)),
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                marginPx = Ui.dp(ctx, 10f),
                topInsetPx = Ui.dp(ctx, 28f)
            )
            lp.x = snapped.x
            lp.y = snapped.y
            runCatching { wm.updateViewLayout(root, lp) }
        }
    }

    private fun render() {
        if (rootView == null) return
        val dark = state.theme == OverlayTheme.DARK_FROST
        val cardBg = if (dark) Color.parseColor("#E818181B") else Color.parseColor("#F2F7F7F5")
        val cardStroke = if (dark) Color.parseColor("#33FFFFFF") else Color.parseColor("#2218181B")
        val chipBg = if (dark) Color.parseColor("#24FFFFFF") else Color.parseColor("#1418181B")
        val primaryInk = if (dark) Color.parseColor("#FAFAFA") else Color.parseColor("#18181B")
        val secondaryInk = if (dark) Color.parseColor("#B8B8C2") else Color.parseColor("#52525B")
        val txAccent = if (dark) Color.parseColor("#FDE68A") else Color.parseColor("#18181B")
        val mutedInk = if (dark) Color.parseColor("#8A8A96") else Color.parseColor("#71717A")
        val dotColor = if (state.recording) Color.parseColor("#EF4444") else Color.parseColor("#71717A")

        expandedBox.visibility = if (state.collapsed) View.GONE else View.VISIBLE
        pillBox.visibility = if (state.collapsed) View.VISIBLE else View.GONE

        expandedBox.background = roundedBox(cardBg, cardStroke, Ui.dp(ctx, 18f).toFloat())
        pillBox.background = roundedBox(cardBg, cardStroke, Ui.dp(ctx, 20f).toFloat())

        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        dotStatus.background = dotDrawable
        pillDot.background = dotDrawable.constantState?.newDrawable()?.mutate() ?: dotDrawable
        updateDotPulse(state.recording)

        tvPillText.text = state.pillLabel()
        tvPillText.setTextColor(primaryInk)

        btnSource.text = "${state.source.label} ⇄"
        btnSource.setTextColor(primaryInk)
        btnSource.background = roundedBox(chipBg, Color.TRANSPARENT, Ui.dp(ctx, 12f).toFloat())

        btnToggleRec.text = if (state.recording) "暂停" else "开始"
        btnToggleRec.setTextColor(if (state.recording) Color.WHITE else primaryInk)
        btnToggleRec.background = roundedBox(
            if (state.recording) Color.parseColor("#DC2626") else chipBg,
            Color.TRANSPARENT,
            Ui.dp(ctx, 12f).toFloat()
        )

        listOf(btnTheme, btnCollapse, btnBackApp, btnClose).forEach { it.setTextColor(secondaryInk) }

        val hint = state.silenceHint
        if (!hint.isNullOrBlank()) {
            tvSilenceBanner.visibility = View.VISIBLE
            tvSilenceBanner.text = "⚠ $hint（点此切麦克风）"
            tvSilenceBanner.setTextColor(if (dark) Color.parseColor("#FDE68A") else Color.parseColor("#92400E"))
            tvSilenceBanner.background = roundedBox(
                if (dark) Color.parseColor("#33F59E0B") else Color.parseColor("#1FF59E0B"),
                Color.parseColor("#44F59E0B"),
                Ui.dp(ctx, 10f).toFloat()
            )
        } else {
            tvSilenceBanner.visibility = View.GONE
        }

        subtitleContainer.removeAllViews()
        if (!state.hasContent) {
            tvEmpty.setTextColor(mutedInk)
            tvEmpty.text = if (state.recording) {
                if (state.source == OverlaySource.SYSTEM) "正在内录系统声音，等待语音…" else "正在麦克风聆听…"
            } else {
                "点「开始」或切「系统内录」即可实时同传字幕"
            }
            subtitleContainer.addView(tvEmpty)
            return
        }

        state.entries.forEachIndexed { idx, entry ->
            val block = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                if (idx > 0) {
                    setPadding(0, Ui.dp(ctx, 6f), 0, 0)
                }
            }
            val srcText = if (entry.langTag.isNotBlank()) "[${entry.langTag}] ${entry.sourceText}" else entry.sourceText
            val tvSrc = TextView(ctx).apply {
                text = srcText
                textSize = if (entry.translation.isNotBlank()) 12.5f else 14f
                setTextColor(if (entry.translation.isNotBlank()) secondaryInk else primaryInk)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(Ui.dp(ctx, 1.5f).toFloat(), 1f)
            }
            block.addView(tvSrc)

            val txDisplay = when {
                entry.translation.isNotBlank() -> entry.translation
                entry.translating -> "翻译中…"
                else -> ""
            }
            if (txDisplay.isNotBlank()) {
                val tvTx = TextView(ctx).apply {
                    text = txDisplay
                    textSize = 14.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(if (entry.translation.isNotBlank()) txAccent else mutedInk)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, Ui.dp(ctx, 2f), 0, 0)
                    setLineSpacing(Ui.dp(ctx, 2f).toFloat(), 1f)
                }
                block.addView(tvTx)
            }
            subtitleContainer.addView(block)
        }

        if (state.draftText.isNotBlank()) {
            val tvDraft = TextView(ctx).apply {
                text = "… ${state.draftText}"
                textSize = 13f
                setTextColor(mutedInk)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.START
                setPadding(0, Ui.dp(ctx, 5f), 0, 0)
            }
            subtitleContainer.addView(tvDraft)
        }
    }

    private fun updateDotPulse(active: Boolean) {
        val target = if (state.collapsed) pillDot else dotStatus
        if (!active) {
            pulseAnim?.cancel()
            pulseAnim = null
            dotStatus.alpha = 1f
            pillDot.alpha = 1f
            return
        }
        if (pulseAnim?.target !== target) {
            pulseAnim?.cancel()
            pulseAnim = ObjectAnimator.ofFloat(target, View.ALPHA, 1f, 0.25f, 1f).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else if (pulseAnim?.isRunning != true) {
            pulseAnim?.start()
        }
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(Ui.dp(ctx, 1f), strokeColor)
            }
        }
}

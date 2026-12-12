package com.yg.frenchasr.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.yg.frenchasr.R
import com.yg.frenchasr.core.TierPreset
import com.yg.frenchasr.core.Ui
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 直观分档滑块控件（支持 3 档 / 4 档等任意离散档位）：
 * - 支持滑动拖拽实时跟随 + 抬手磁吸到最近档位；
 * - 支持直接点按轨道或下方文字标签平滑跳档；
 * - 轨道带清晰刻度圆点 + 黑曜石已选进度条 + 白底黑边圆形滑钮；
 * - 全部颜色与尺寸均引用设计令牌（colors.xml / dimens.xml）。
 */
class TierSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var labels: List<String> = TierPreset.TRANSLATE_LABELS
    private var selectedIndex: Int = 0
    private var visualPos: Float = 0f
    private var dragging = false
    private var snapAnim: ValueAnimator? = null

    var onIndexSelected: ((Int) -> Unit)? = null

    private val maxIndex: Int get() = (labels.size - 1).coerceAtLeast(1)

    private val trackHeightPx = Ui.dp(context, 4f).toFloat()
    private val dotRadiusPx = Ui.dp(context, 4.5f).toFloat()
    private val thumbRadiusPx = Ui.dp(context, 9.5f).toFloat()
    private val thumbStrokePx = Ui.dp(context, 2.2f).toFloat()
    private val sideInsetPx = Ui.dp(context, 18f).toFloat()
    private val trackCenterYPx = Ui.dp(context, 16f).toFloat()
    private val labelBaselineOffsetPx = Ui.dp(context, 40f).toFloat()
    private val totalHeightPx = Ui.dp(context, 48f)

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ui.color(context, R.color.slider_track_bg)
    }

    private val trackActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ui.color(context, R.color.accent_obsidian)
    }

    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Ui.color(context, R.color.bg_surface)
        setShadowLayer(
            Ui.dp(context, 3f).toFloat(),
            0f,
            Ui.dp(context, 1f).toFloat(),
            Ui.color(context, R.color.shadow_bubble)
        )
    }

    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = thumbStrokePx
        color = Ui.color(context, R.color.accent_obsidian)
    }

    private val labelActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.color(context, R.color.text_primary)
        textSize = resources.getDimension(R.dimen.fs_caption)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private val labelMutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.color(context, R.color.text_muted)
        textSize = resources.getDimension(R.dimen.fs_caption)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    init {
        isClickable = true
        isFocusable = true
    }

    /** 配置档位标签列表（至少 2 项） */
    fun setLabels(next: List<String>) {
        if (next.size < 2) return
        labels = next
        selectedIndex = selectedIndex.coerceIn(0, maxIndex)
        visualPos = visualPos.coerceIn(0f, maxIndex.toFloat())
        invalidate()
    }

    fun getSelectedIndex(): Int = selectedIndex

    fun setSelectedIndex(index: Int, animate: Boolean = false) {
        val target = index.coerceIn(0, maxIndex)
        selectedIndex = target
        snapAnim?.cancel()
        if (!animate) {
            visualPos = target.toFloat()
            invalidate()
            return
        }
        animateTo(target.toFloat())
    }

    private fun animateTo(target: Float) {
        snapAnim?.cancel()
        val start = visualPos
        if (abs(start - target) < 0.005f) {
            visualPos = target
            invalidate()
            return
        }
        snapAnim = ValueAnimator.ofFloat(start, target).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                visualPos = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(Ui.dp(context, 240f), widthMeasureSpec)
        val h = resolveSize(totalHeightPx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun trackLeft(): Float = paddingLeft + sideInsetPx
    private fun trackRight(): Float = (width - paddingRight - sideInsetPx).coerceAtLeast(trackLeft() + 1f)
    private fun xForPos(pos: Float): Float {
        val l = trackLeft()
        val r = trackRight()
        val maxF = maxIndex.toFloat()
        return l + (r - l) * (pos.coerceIn(0f, maxF) / maxF)
    }

    private fun posForX(x: Float): Float {
        val l = trackLeft()
        val r = trackRight()
        val maxF = maxIndex.toFloat()
        return (((x - l) / (r - l)) * maxF).coerceIn(0f, maxF)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = trackLeft()
        val r = trackRight()
        val cy = trackCenterYPx
        val halfH = trackHeightPx / 2f
        val thumbX = xForPos(visualPos)
        val last = maxIndex

        // 1. 底层灰色圆角轨道
        canvas.drawRoundRect(l, cy - halfH, r, cy + halfH, halfH, halfH, trackBgPaint)

        // 2. 左侧已激活黑曜石轨道
        if (thumbX > l) {
            canvas.drawRoundRect(l, cy - halfH, thumbX, cy + halfH, halfH, halfH, trackActivePaint)
        }

        // 3. 各档位刻度圆点
        for (i in 0..last) {
            val nx = xForPos(i.toFloat())
            val reached = nx <= thumbX + 1f
            canvas.drawCircle(nx, cy, dotRadiusPx, if (reached) trackActivePaint else trackBgPaint)
        }

        // 4. 圆形滑块
        canvas.drawCircle(thumbX, cy, thumbRadiusPx, thumbFillPaint)
        canvas.drawCircle(thumbX, cy, thumbRadiusPx - thumbStrokePx / 2f, thumbRingPaint)

        // 5. 下方档位文字标签（首左、末右、中居，防止贴边截断）
        val activeIdx = visualPos.roundToInt().coerceIn(0, last)
        for (i in 0..last) {
            val text = labels.getOrElse(i) { "" }
            val paint = if (i == activeIdx) labelActivePaint else labelMutedPaint
            val nx = xForPos(i.toFloat())
            paint.textAlign = when (i) {
                0 -> Paint.Align.LEFT
                last -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            val drawX = when (i) {
                0 -> (nx - thumbRadiusPx).coerceAtLeast(paddingLeft.toFloat())
                last -> (nx + thumbRadiusPx).coerceAtMost((width - paddingRight).toFloat())
                else -> nx
            }
            canvas.drawText(text, drawX, labelBaselineOffsetPx, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                snapAnim?.cancel()
                dragging = true
                visualPos = posForX(event.x)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    visualPos = posForX(event.x)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
                val snapped = posForX(event.x).roundToInt().coerceIn(0, maxIndex)
                val changed = snapped != selectedIndex
                selectedIndex = snapped
                animateTo(snapped.toFloat())
                if (changed && event.actionMasked == MotionEvent.ACTION_UP) {
                    onIndexSelected?.invoke(snapped)
                }
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        snapAnim?.cancel()
    }
}

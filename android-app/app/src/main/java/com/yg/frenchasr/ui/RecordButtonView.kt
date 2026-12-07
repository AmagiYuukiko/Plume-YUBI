package com.yg.frenchasr.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.yg.frenchasr.R
import com.yg.frenchasr.core.Ui
import kotlin.math.sin

/**
 * 底部唯一录音键：
 *  - 待机态：64dp 黑曜石圆钮 + 白色极简线框麦克风图标 + 柔和投影；
 *  - 录音态：平滑过渡为珊瑚红 + 白色圆角停止方块 + 3 层同心半透明珊瑚红声波扩散环，
 *    扩散半径直接由实时音频电平与呼吸相位驱动。
 */
class RecordButtonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val buttonDiameterPx = Ui.dim(context, R.dimen.record_btn_size).toFloat()
    private val buttonRadiusPx = buttonDiameterPx / 2f
    private val micIconSizePx = Ui.dp(context, 24f)
    private val stopIconSizePx = Ui.dp(context, 20f)
    private val shadowRadiusPx = Ui.dp(context, 10f).toFloat()
    private val shadowDyPx = Ui.dp(context, 4f).toFloat()

    private val idleColor = Ui.color(context, R.color.accent_obsidian)
    private val recordingColor = Ui.color(context, R.color.status_recording)
    private val shadowIdleColor = 0x3318181B
    private val shadowRecColor = 0x44E11D48

    private val micDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_mic_outline)
    private val stopDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_stop_square)

    private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = idleColor
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = recordingColor
    }

    private var recording = false
    private var transitionProgress = 0f
    private var pressScale = 1f
    private var smoothedLevel = 0f
    private var targetLevel = 0f
    private var breathPhase = 0f

    private val colorEvaluator = ArgbEvaluator()
    private var stateAnim: ValueAnimator? = null
    private var pressAnim: ValueAnimator? = null
    private var waveAnim: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        updateShadow()
    }

    fun isRecordingState(): Boolean = recording

    fun setRecording(active: Boolean, animate: Boolean = true) {
        if (recording == active) return
        recording = active
        contentDescription = if (active) "停止录音" else "开始录音"

        stateAnim?.cancel()
        if (!animate) {
            transitionProgress = if (active) 1f else 0f
            applyColors()
            if (active) startWaveLoop() else stopWaveLoop()
            invalidate()
            return
        }

        val start = transitionProgress
        val end = if (active) 1f else 0f
        stateAnim = ValueAnimator.ofFloat(start, end).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                transitionProgress = anim.animatedValue as Float
                applyColors()
                invalidate()
            }
            start()
        }
        if (active) {
            startWaveLoop()
        } else {
            targetLevel = 0f
            smoothedLevel = 0f
            stopWaveLoop()
        }
    }

    /** 绑定原有实时音量电平（0..1），驱动同心声波扩散 */
    fun setAudioLevel(level: Float, speaking: Boolean) {
        val clamped = level.coerceIn(0f, 1f)
        // 说话时抬高响应敏感度，安静时保持轻微呼吸感
        targetLevel = if (speaking) (0.28f + clamped * 0.72f).coerceAtMost(1f) else (clamped * 0.45f)
        if (!recording && transitionProgress <= 0.01f) return
        invalidate()
    }

    private fun applyColors() {
        buttonPaint.color = colorEvaluator.evaluate(transitionProgress, idleColor, recordingColor) as Int
        updateShadow()
    }

    private fun updateShadow() {
        val shadowColor = colorEvaluator.evaluate(transitionProgress, shadowIdleColor, shadowRecColor) as Int
        buttonPaint.setShadowLayer(shadowRadiusPx, 0f, shadowDyPx, shadowColor)
    }

    private fun startWaveLoop() {
        if (waveAnim?.isRunning == true) return
        waveAnim = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                breathPhase = anim.animatedValue as Float
                // 平滑追随电平，上升快、回落柔和
                val alpha = if (targetLevel > smoothedLevel) 0.35f else 0.14f
                smoothedLevel += (targetLevel - smoothedLevel) * alpha
                invalidate()
            }
            start()
        }
    }

    private fun stopWaveLoop() {
        waveAnim?.cancel()
        waveAnim = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isPointInsideHitArea(event.x, event.y)) {
                    animatePress(0.93f)
                    return super.onTouchEvent(event)
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animatePress(1f)
            }
        }
        return super.onTouchEvent(event)
    }

    private fun isPointInsideHitArea(x: Float, y: Float): Boolean {
        val cx = width / 2f
        val cy = height / 2f
        val dx = x - cx
        val dy = y - cy
        val hitRadius = buttonRadiusPx + Ui.dp(context, 14f)
        return dx * dx + dy * dy <= hitRadius * hitRadius
    }

    private fun animatePress(target: Float) {
        pressAnim?.cancel()
        pressAnim = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = 120L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pressScale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = Ui.dim(context, R.dimen.record_host_size)
        val w = resolveSize(desired, widthMeasureSpec)
        val h = resolveSize(desired, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxAvailRadius = minOf(cx, cy) - Ui.dp(context, 4f)

        // 1. 录音态：3 层半透明珊瑚红同心声波环（0.18 → 0.08 → 0.03）
        if (transitionProgress > 0.01f) {
            val breath = 0.5f + 0.5f * sin(breathPhase.toDouble()).toFloat()
            val energy = (0.18f + smoothedLevel * 0.72f + breath * 0.14f).coerceIn(0f, 1.05f)
            val baseSpan = (maxAvailRadius - buttonRadiusPx).coerceAtLeast(Ui.dp(context, 24f).toFloat())

            val ringRatios = floatArrayOf(1.00f, 0.68f, 0.38f)
            val ringAlphas = floatArrayOf(0.038f, 0.085f, 0.175f)
            for (i in ringRatios.indices) {
                val r = buttonRadiusPx + baseSpan * ringRatios[i] * (0.52f + 0.48f * energy) * transitionProgress
                ringPaint.alpha = (255f * ringAlphas[i] * transitionProgress).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r, ringPaint)
            }
        }

        // 2. 中心 64dp 圆形主按钮
        canvas.save()
        canvas.scale(pressScale, pressScale, cx, cy)
        canvas.drawCircle(cx, cy, buttonRadiusPx, buttonPaint)

        // 3. 麦克风 ↔ 停止圆角方块平滑切换
        if (transitionProgress < 0.99f && micDrawable != null) {
            val a = ((1f - transitionProgress) * 255f).toInt().coerceIn(0, 255)
            val half = (micIconSizePx / 2f * (1f - 0.18f * transitionProgress)).toInt()
            micDrawable.alpha = a
            micDrawable.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            micDrawable.draw(canvas)
        }
        if (transitionProgress > 0.01f && stopDrawable != null) {
            val a = (transitionProgress * 255f).toInt().coerceIn(0, 255)
            val half = (stopIconSizePx / 2f * (0.82f + 0.18f * transitionProgress)).toInt()
            stopDrawable.alpha = a
            stopDrawable.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            stopDrawable.draw(canvas)
        }
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stateAnim?.cancel()
        pressAnim?.cancel()
        stopWaveLoop()
    }
}

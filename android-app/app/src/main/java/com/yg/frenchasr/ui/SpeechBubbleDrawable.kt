package com.yg.frenchasr.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import com.yg.frenchasr.R
import com.yg.frenchasr.core.Ui
import kotlin.math.ceil

/**
 * 紧凑漫画对话框气泡背景：
 * - 单一连续 Path 绘制紧致圆角矩形 + 贴底角小尖角（A 侧左下角向左、B 侧右下角向右），
 *   尖角与底边平齐，几乎不浪费纵向与横向留白；
 * - 支持实线定稿态（带极轻柔投影 + 1dp 细描边）与虚线草稿态；
 * - 全部颜色与尺寸均来自设计系统 token。
 */
class SpeechBubbleDrawable(
    private val tailSide: TailSide,
    fillColor: Int,
    strokeColor: Int,
    strokeWidthPx: Float,
    private val cornerRadiusPx: Float,
    private val tailWidthPx: Float,
    private val tailHeightPx: Float,
    private val contentPadH: Int,
    private val contentPadV: Int,
    shadowColor: Int = Color.TRANSPARENT,
    shadowRadiusPx: Float = 0f,
    shadowDyPx: Float = 0f,
    dashed: Boolean = false,
    dashWidthPx: Float = 0f,
    dashGapPx: Float = 0f
) : Drawable() {

    enum class TailSide { NONE, LEFT, RIGHT }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
        if (shadowRadiusPx > 0f && shadowColor != Color.TRANSPARENT) {
            setShadowLayer(shadowRadiusPx, 0f, shadowDyPx, shadowColor)
        }
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = strokeColor
        strokeWidth = strokeWidthPx
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        if (dashed && dashWidthPx > 0f && dashGapPx > 0f) {
            pathEffect = DashPathEffect(floatArrayOf(dashWidthPx, dashGapPx), 0f)
        }
    }

    private val path = Path()
    private val arcRect = RectF()
    private val halfStroke = strokeWidthPx / 2f

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuildPath(bounds)
    }

    private fun rebuildPath(b: Rect) {
        path.reset()
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val left = b.left + halfStroke + if (tailSide == TailSide.LEFT) tailWidthPx else 0f
        val top = b.top + halfStroke
        val right = b.right - halfStroke - if (tailSide == TailSide.RIGHT) tailWidthPx else 0f
        val bottom = b.bottom - halfStroke

        val bodyW = (right - left).coerceAtLeast(1f)
        val bodyH = (bottom - top).coerceAtLeast(1f)
        val r = minOf(cornerRadiusPx, bodyW / 2f, bodyH / 2f).coerceAtLeast(0f)

        if (tailSide == TailSide.NONE) {
            arcRect.set(left, top, right, bottom)
            path.addRoundRect(arcRect, r, r, Path.Direction.CW)
            return
        }

        // 贴底角小尖角：沿底部圆角位置收出一个紧致平滑的小尖喙，底边平齐
        val th = minOf(tailHeightPx, (bodyH - r).coerceAtLeast(0f))
        val footInset = minOf(r * 0.72f, bodyW * 0.25f)

        path.moveTo(left + r, top)
        // 顶边 → 右上角
        path.lineTo(right - r, top)
        arcRect.set(right - 2f * r, top, right, top + 2f * r)
        path.arcTo(arcRect, 270f, 90f, false)

        if (tailSide == TailSide.RIGHT) {
            // 右边向下到贴底角尖喙
            val tipX = b.right - halfStroke
            val tailTopY = (bottom - th).coerceAtLeast(top + r)
            path.lineTo(right, tailTopY)
            // 外沿轻弧滑向右下角尖端，再平稳收进底边
            path.quadTo(right, bottom - th * 0.16f, tipX, bottom)
            path.quadTo(right + tailWidthPx * 0.12f, bottom, right - footInset, bottom)

            // 底边 → 左下角（标准圆角）
            path.lineTo(left + r, bottom)
            arcRect.set(left, bottom - 2f * r, left + 2f * r, bottom)
            path.arcTo(arcRect, 90f, 90f, false)
        } else {
            // 右下角（标准圆角）
            path.lineTo(right, bottom - r)
            arcRect.set(right - 2f * r, bottom - 2f * r, right, bottom)
            path.arcTo(arcRect, 0f, 90f, false)

            // 底边向左到贴底角尖喙
            val tipX = b.left + halfStroke
            val tailTopY = (bottom - th).coerceAtLeast(top + r)
            path.lineTo(left + footInset, bottom)
            path.quadTo(left - tailWidthPx * 0.12f, bottom, tipX, bottom)
            path.quadTo(left, bottom - th * 0.16f, left, tailTopY)
        }

        // 左边向上 → 左上角闭合
        path.lineTo(left, top + r)
        arcRect.set(left, top, left + 2f * r, top + 2f * r)
        path.arcTo(arcRect, 180f, 90f, false)
        path.close()
    }

    override fun draw(canvas: Canvas) {
        if (path.isEmpty) return
        canvas.drawPath(path, fillPaint)
        if (strokePaint.strokeWidth > 0f) {
            canvas.drawPath(path, strokePaint)
        }
    }

    override fun getPadding(padding: Rect): Boolean {
        // 内边距由 applyContentPadding 显式写入视图，避免 RippleDrawable / XML paddingStart 覆盖导致左右不对称
        return false
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        fun finalBubble(context: Context, tailSide: TailSide, isSideB: Boolean): Drawable {
            val fill = Ui.color(
                context,
                when {
                    tailSide == TailSide.NONE -> R.color.bg_surface
                    isSideB -> R.color.bg_bubble_b
                    else -> R.color.bg_bubble_a
                }
            )
            val stroke = Ui.color(
                context,
                if (tailSide != TailSide.NONE && isSideB) R.color.border_bubble_b else R.color.border_bubble
            )
            val shadow = Ui.color(context, R.color.shadow_bubble)
            val strokeW = Ui.dim(context, R.dimen.stroke).toFloat()
            val radius = Ui.dim(context, R.dimen.radius_bubble).toFloat()
            val tailW = Ui.dim(context, R.dimen.bubble_tail_w).toFloat()
            val tailH = Ui.dim(context, R.dimen.bubble_tail_h).toFloat()
            val padH = Ui.dim(context, R.dimen.bubble_pad)
            val padV = Ui.dim(context, R.dimen.bubble_pad_v)

            val content = SpeechBubbleDrawable(
                tailSide = tailSide,
                fillColor = fill,
                strokeColor = stroke,
                strokeWidthPx = strokeW,
                cornerRadiusPx = radius,
                tailWidthPx = tailW,
                tailHeightPx = tailH,
                contentPadH = padH,
                contentPadV = padV,
                shadowColor = shadow,
                shadowRadiusPx = Ui.dp(context, 2.5f).toFloat(),
                shadowDyPx = Ui.dp(context, 1f).toFloat()
            )
            val mask = SpeechBubbleDrawable(
                tailSide = tailSide,
                fillColor = Color.WHITE,
                strokeColor = Color.WHITE,
                strokeWidthPx = 0f,
                cornerRadiusPx = radius,
                tailWidthPx = tailW,
                tailHeightPx = tailH,
                contentPadH = padH,
                contentPadV = padV
            )
            return RippleDrawable(
                ColorStateList.valueOf(Ui.color(context, R.color.ripple)),
                content,
                mask
            ).apply {
                paddingMode = LayerDrawable.PADDING_MODE_STACK
            }
        }

        /**
         * 为气泡容器写入严格对称的内边距：
         *  - 气泡描边内缘到文字的距离在左/右完全相等（均等于 `bubble_pad`）；
         *  - 尖角所在一侧额外补偿 `bubble_tail_w`，避免 XML `paddingStart/End` 覆盖导致尖角侧文字贴边。
         */
        fun applyContentPadding(view: View, tailSide: TailSide) {
            val ctx = view.context
            val strokePx = ceil(Ui.dim(ctx, R.dimen.stroke).toDouble()).toInt()
            val tailPx = ceil(Ui.dim(ctx, R.dimen.bubble_tail_w).toDouble()).toInt()
            val padH = Ui.dim(ctx, R.dimen.bubble_pad)
            val padV = Ui.dim(ctx, R.dimen.bubble_pad_v)
            val extraStart = if (tailSide == TailSide.LEFT) tailPx else 0
            val extraEnd = if (tailSide == TailSide.RIGHT) tailPx else 0
            view.setPaddingRelative(
                padH + strokePx + extraStart,
                padV + strokePx,
                padH + strokePx + extraEnd,
                padV + strokePx
            )
        }

        fun draftBubble(context: Context, tailSide: TailSide, isSideB: Boolean): Drawable {
            val fill = Ui.color(
                context,
                when {
                    tailSide == TailSide.NONE -> R.color.bg_surface_draft
                    isSideB -> R.color.bg_bubble_draft_b
                    else -> R.color.bg_bubble_draft_a
                }
            )
            val stroke = Ui.color(context, R.color.border_draft)
            val strokeW = Ui.dim(context, R.dimen.stroke).toFloat()
            val radius = Ui.dim(context, R.dimen.radius_bubble).toFloat()
            val tailW = Ui.dim(context, R.dimen.bubble_tail_w).toFloat()
            val tailH = Ui.dim(context, R.dimen.bubble_tail_h).toFloat()
            val padH = Ui.dim(context, R.dimen.bubble_pad)
            val padV = Ui.dim(context, R.dimen.bubble_pad_v)

            return SpeechBubbleDrawable(
                tailSide = tailSide,
                fillColor = fill,
                strokeColor = stroke,
                strokeWidthPx = strokeW,
                cornerRadiusPx = radius,
                tailWidthPx = tailW,
                tailHeightPx = tailH,
                contentPadH = padH,
                contentPadV = padV,
                dashed = true,
                dashWidthPx = Ui.dp(context, 4f).toFloat(),
                dashGapPx = Ui.dp(context, 3f).toFloat()
            )
        }
    }
}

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
import android.graphics.drawable.RippleDrawable
import com.yg.frenchasr.R
import com.yg.frenchasr.core.Ui

/**
 * 漫画风对话框气泡背景：
 * - 单一连续 Path 绘制圆角矩形 + 左侧 / 右侧自然融合的小箭头（无接缝、任意 DPI 清晰）；
 * - 支持实线定稿态与虚线草稿态；
 * - 通过 [getPadding] 自动把箭头占用的外扩宽度让出来，文字与分割线不会压到箭头上；
 * - 全部颜色与尺寸均来自设计系统 token（colors.xml / dimens.xml）。
 */
class SpeechBubbleDrawable(
    private val tailSide: TailSide,
    fillColor: Int,
    strokeColor: Int,
    strokeWidthPx: Float,
    private val cornerRadiusPx: Float,
    private val tailWidthPx: Float,
    private val tailHeightPx: Float,
    private val tailBottomOffsetPx: Float,
    private val contentPadH: Int,
    private val contentPadV: Int,
    dashed: Boolean = false,
    dashWidthPx: Float = 0f,
    dashGapPx: Float = 0f
) : Drawable() {

    enum class TailSide { NONE, LEFT, RIGHT }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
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
        // 带尖角时圆角不超过高度的 1/3，确保即使单字短气泡（如「嗯」「Oui」）也有足够直边画清晰小箭头
        val maxR = if (tailSide == TailSide.NONE) bodyH / 2f else bodyH / 3f
        val r = minOf(cornerRadiusPx, bodyW / 2f, maxR).coerceAtLeast(0f)

        if (tailSide == TailSide.NONE) {
            arcRect.set(left, top, right, bottom)
            path.addRoundRect(arcRect, r, r, Path.Direction.CW)
            return
        }

        // 垂直直边范围 [top + r, bottom - r]；极短气泡时自动收缩箭头高度，绝不侵入圆角
        val straightTop = top + r
        val straightBottom = bottom - r
        val availH = (straightBottom - straightTop).coerceAtLeast(0f)
        val th = minOf(tailHeightPx, availH)
        val tailBottomY = if (availH > th) {
            (bottom - tailBottomOffsetPx).coerceIn(straightTop + th, straightBottom)
        } else {
            straightBottom
        }
        val tailTopY = (tailBottomY - th).coerceAtLeast(straightTop)
        val tipY = (tailBottomY + th * 0.14f).coerceAtMost(bottom - halfStroke)

        // 顺时针一笔绘出完整气泡 + 尖角
        path.moveTo(left + r, top)
        // 顶边 → 右上角
        path.lineTo(right - r, top)
        arcRect.set(right - 2f * r, top, right, top + 2f * r)
        path.arcTo(arcRect, 270f, 90f, false)

        // 右边（如为 B 侧，无缝插入向右的漫画尖角）
        if (tailSide == TailSide.RIGHT && th > 2f) {
            val tipX = b.right - halfStroke
            path.lineTo(right, tailTopY)
            // 上沿略微外弧、下沿收紧，呈现精致的漫画对话框小箭头
            path.quadTo(right + tailWidthPx * 0.42f, tailTopY + th * 0.72f, tipX, tipY)
            path.quadTo(right + tailWidthPx * 0.34f, tailBottomY + th * 0.08f, right, tailBottomY)
        }

        // 右下角
        path.lineTo(right, bottom - r)
        arcRect.set(right - 2f * r, bottom - 2f * r, right, bottom)
        path.arcTo(arcRect, 0f, 90f, false)

        // 底边 → 左下角
        path.lineTo(left + r, bottom)
        arcRect.set(left, bottom - 2f * r, left + 2f * r, bottom)
        path.arcTo(arcRect, 90f, 90f, false)

        // 左边（如为 A 侧，无缝插入向左的漫画尖角）
        if (tailSide == TailSide.LEFT && th > 2f) {
            val tipX = b.left + halfStroke
            path.lineTo(left, tailBottomY)
            path.quadTo(left - tailWidthPx * 0.34f, tailBottomY + th * 0.08f, tipX, tipY)
            path.quadTo(left - tailWidthPx * 0.42f, tailTopY + th * 0.72f, left, tailTopY)
        }

        // 左上角闭合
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
        val extraLeft = if (tailSide == TailSide.LEFT) tailWidthPx.toInt() else 0
        val extraRight = if (tailSide == TailSide.RIGHT) tailWidthPx.toInt() else 0
        padding.set(contentPadH + extraLeft, contentPadV, contentPadH + extraRight, contentPadV)
        return true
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
            val stroke = Ui.color(context, R.color.border_bubble)
            val strokeW = Ui.dim(context, R.dimen.stroke).toFloat()
            val radius = Ui.dim(context, R.dimen.radius_bubble).toFloat()
            val tailW = Ui.dim(context, R.dimen.bubble_tail_w).toFloat()
            val tailH = Ui.dim(context, R.dimen.bubble_tail_h).toFloat()
            val tailOff = Ui.dim(context, R.dimen.bubble_tail_offset_bottom).toFloat()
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
                tailBottomOffsetPx = tailOff,
                contentPadH = padH,
                contentPadV = padV
            )
            val mask = SpeechBubbleDrawable(
                tailSide = tailSide,
                fillColor = Color.WHITE,
                strokeColor = Color.WHITE,
                strokeWidthPx = 0f,
                cornerRadiusPx = radius,
                tailWidthPx = tailW,
                tailHeightPx = tailH,
                tailBottomOffsetPx = tailOff,
                contentPadH = padH,
                contentPadV = padV
            )
            return RippleDrawable(
                ColorStateList.valueOf(Ui.color(context, R.color.ripple)),
                content,
                mask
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
            val tailOff = Ui.dim(context, R.dimen.bubble_tail_offset_bottom).toFloat()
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
                tailBottomOffsetPx = tailOff,
                contentPadH = padH,
                contentPadV = padV,
                dashed = true,
                dashWidthPx = Ui.dp(context, 4f).toFloat(),
                dashGapPx = Ui.dp(context, 3f).toFloat()
            )
        }
    }
}

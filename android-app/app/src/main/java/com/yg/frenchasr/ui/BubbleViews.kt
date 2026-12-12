package com.yg.frenchasr.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.widget.AppCompatTextView
import kotlin.math.ceil

/**
 * 紧致多行文本框：
 * Android 默认 TextView 在 `wrap_content` 且折行（lineCount > 1）时，仍会把测量宽度撑满整个
 * `AT_MOST` 上限，导致气泡文字右侧留出一大块不对称空白。
 * 本类在折行后按实际最宽一行内容（[android.text.Layout.getLineMax]，不含行尾空格）收缩宽度，
 * 让气泡文字到左右内边界的距离严格一致。
 */
class TightTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val l = layout ?: return
        if (l.lineCount > 1 && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
            var maxLine = 0f
            for (i in 0 until l.lineCount) {
                val w = l.getLineMax(i)
                if (w > maxLine) maxLine = w
            }
            val tightW = ceil(maxLine.toDouble()).toInt() + compoundPaddingLeft + compoundPaddingRight
            if (tightW in 1 until measuredWidth) {
                setMeasuredDimension(tightW, measuredHeight)
            }
        }
    }
}

/**
 * 气泡内部分割线：
 * 普通 `View` 在 `wrap_content` 父容器里设为 `match_parent` 时，`View.getDefaultSize` 会把
 * `AT_MOST` 直接当成测量宽度，进而把整张短句气泡撑到最大宽度、造成右侧大面积空白。
 * 本类在 `AT_MOST` 阶段只报告最小宽度（0），在父容器确定最终宽度的 `EXACTLY` 阶段再拉满。
 */
class BubbleDividerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(widthMeasureSpec)
            else -> suggestedMinimumWidth
        }
        val h = getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }
}

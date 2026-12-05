package com.yg.frenchasr.core

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.yg.frenchasr.R

/**
 * 设计系统在代码侧的唯一入口。
 *
 * 规则：动态创建的视图不允许直接写 dp / sp / 颜色字面量，一律走这里。
 * 数值全部来自 res/values/dimens.xml 与 res/values/colors.xml（暗色由 values-night 覆盖），
 * 所以 UI 里改一个令牌，XML 与 Kotlin 两侧同时生效。
 */
object Ui {

    /** dp → px */
    fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** 读 dimen 令牌（dp） */
    fun dim(ctx: Context, res: Int): Int = ctx.resources.getDimensionPixelSize(res)

    /** 读字号令牌并直接作用到 TextView（保持 sp 随系统字体缩放） */
    fun textSize(tv: TextView, res: Int) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, tv.resources.getDimension(res))
    }

    fun color(ctx: Context, res: Int): Int = ContextCompat.getColor(ctx, res)

    /** 状态胶囊：中性 / 成功 / 警示 / 失败 / 主色 */
    enum class Tone { NEUTRAL, OK, WARN, ERR, ACCENT }

    fun pill(tv: TextView, tone: Tone, text: String? = null) {
        if (text != null) tv.text = text
        val (bg, fg) = when (tone) {
            Tone.OK -> R.drawable.bg_pill_ok to R.color.ok
            Tone.WARN -> R.drawable.bg_pill_warn to R.color.warn
            Tone.ERR -> R.drawable.bg_pill_err to R.color.err
            Tone.ACCENT -> R.drawable.bg_pill_accent to R.color.accent
            Tone.NEUTRAL -> R.drawable.bg_pill to R.color.text_soft
        }
        tv.setBackgroundResource(bg)
        tv.setTextColor(color(tv.context, fg))
    }

    /** 选中态 chip 的文字色：选中走主色，未选中走次要文字色 */
    fun chipText(tv: TextView, selected: Boolean) {
        tv.setTextColor(color(tv.context, if (selected) R.color.accent else R.color.text_soft))
        tv.isSelected = selected
    }

    /** 统一的内边距：全部来自间距栅格 */
    fun pad(v: View, l: Int, t: Int, r: Int, b: Int) {
        val c = v.context
        v.setPadding(dp(c, l.toFloat()), dp(c, t.toFloat()), dp(c, r.toFloat()), dp(c, b.toFloat()))
    }

    /**
     * 行内「标签 + 数值」：标签弱化、数值加粗提亮。
     * 解决旧界面把两者拼成一句普通灰字、拖动时整行跳动的可读性问题。
     */
    fun labelValue(tv: TextView, label: String, value: String) {
        val ctx = tv.context
        val s = SpannableString("$label  $value")
        val cut = label.length
        s.setSpan(ForegroundColorSpan(color(ctx, R.color.text_soft)), 0, cut, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(color(ctx, R.color.text)), cut, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(StyleSpan(Typeface.BOLD), cut, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tv.text = s
    }

    /**
     * 一行「状态 + 说明」：状态用语义色，说明退到次要文字色。
     * 旧界面把整段说明刷成绿色/琥珀色，语义色被当装饰用，读起来像告警墙。
     */
    fun statusWithNote(tv: TextView, status: String, note: String, tone: Tone = Tone.NEUTRAL) {
        val ctx = tv.context
        val fg = when (tone) {
            Tone.OK -> R.color.ok
            Tone.WARN -> R.color.warn
            Tone.ERR -> R.color.err
            Tone.ACCENT -> R.color.accent
            Tone.NEUTRAL -> R.color.text_soft
        }
        val full = if (note.isBlank()) status else "$status · $note"
        val s = SpannableString(full)
        s.setSpan(ForegroundColorSpan(color(ctx, fg)), 0, status.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (note.isNotBlank()) {
            s.setSpan(
                ForegroundColorSpan(color(ctx, R.color.text_dim)),
                status.length, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        tv.text = s
    }
}
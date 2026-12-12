package com.yg.frenchasr.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.yg.frenchasr.R
import com.yg.frenchasr.core.FinalLine
import com.yg.frenchasr.core.LangPolicy
import com.yg.frenchasr.core.RouteDecision
import com.yg.frenchasr.core.SpeakerSide
import com.yg.frenchasr.core.Ui

/**
 * 聊天流条目模型：
 *  - [FinalItem]：定稿气泡（单语模式全宽暖白卡；双语模式漫画风左右对话框，A 侧箭头向左、B 侧箭头向右）；
 *  - [DraftItem]：实时推理虚线草稿气泡（双语双按钮下同样带对应一侧的虚线漫画小箭头）。
 */
sealed class ChatItem(val stableId: Long) {

    data class FinalItem(
        val idNum: Long,
        val line: FinalLine,
        val wallTime: String,
        val route: RouteDecision? = null,
        val translating: Boolean = false,
        val error: String? = null,
        val warning: String? = null,
        val suggestedEngine: String? = null,
        var translationRevealed: Boolean = false
    ) : ChatItem(idNum)

    data class DraftItem(
        val text: String,
        val speaking: Boolean,
        val wallTime: String,
        val speakerSide: SpeakerSide? = null,
        val speakerLang: String? = null,
        val headerHint: String? = null,
        val statusOverride: String? = null
    ) : ChatItem(DRAFT_STABLE_ID)

    companion object {
        const val DRAFT_STABLE_ID = Long.MAX_VALUE - 1
    }
}

class ChatAdapter(
    private val onLongPress: (ChatItem.FinalItem) -> Unit,
    private val onRetryTranslate: (ChatItem.FinalItem) -> Unit,
    private val onSwitchEngineAndTranslate: (ChatItem.FinalItem, String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<ChatItem.FinalItem>()
    private var draft: ChatItem.DraftItem? = null

    /**
     * 是否在双语气泡顶部展示 `A ·` / `B ·` 说话人编号。
     * 仅当底部存在 A/B 切换按钮（双按钮锁定模式）时展示；自动检测语种的模型隐藏 A/B 按钮，
     * 气泡头也同步只展示语种名（如「中文 · 11:38」/「11:38 · 法语」），保持界面逻辑一致。
     */
    var showSpeakerPrefix: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    init {
        setHasStableIds(true)
    }

    fun isEmpty(): Boolean = items.isEmpty() && draft == null

    fun finalLines(): List<FinalLine> = items.map { it.line }

    fun allFinals(): List<ChatItem.FinalItem> = items.toList()

    fun replaceFinals(next: List<ChatItem.FinalItem>) {
        items.clear()
        items.addAll(next)
        draft = null
        notifyDataSetChanged()
    }

    fun indexOfFinal(lineId: String): Int = items.indexOfFirst { it.line.id == lineId }

    fun getFinal(index: Int): ChatItem.FinalItem? = items.getOrNull(index)

    fun addFinal(item: ChatItem.FinalItem): Int {
        items.add(item)
        val pos = items.size - 1
        notifyItemInserted(pos)
        return pos
    }

    fun updateFinal(lineId: String, transform: (ChatItem.FinalItem) -> ChatItem.FinalItem) {
        val idx = indexOfFinal(lineId)
        if (idx < 0) return
        items[idx] = transform(items[idx])
        notifyItemChanged(idx, PAYLOAD_TRANSLATION)
    }

    /** 按 line.id 原地刷新已有气泡的说话人标签（如 S1 / S2），保留其余状态与译文。 */
    fun applySpeakerLabels(labeledLines: List<FinalLine>) {
        if (labeledLines.isEmpty() || items.isEmpty()) return
        val byId = HashMap<String, String>(labeledLines.size)
        for (line in labeledLines) {
            byId[line.id] = line.speakerLabel
        }
        for (i in items.indices) {
            val current = items[i]
            val nextLabel = byId[current.line.id] ?: continue
            if (current.line.speakerLabel != nextLabel) {
                items[i] = current.copy(line = current.line.copy(speakerLabel = nextLabel))
                notifyItemChanged(i, PAYLOAD_SPEAKER)
            }
        }
    }

    fun removeFinal(lineId: String) {
        val idx = indexOfFinal(lineId)
        if (idx < 0) return
        items.removeAt(idx)
        notifyItemRemoved(idx)
    }

    fun setDraft(next: ChatItem.DraftItem?) {
        val hadDraft = draft != null
        draft = next
        val draftPos = items.size
        when {
            !hadDraft && next != null -> notifyItemInserted(draftPos)
            hadDraft && next == null -> notifyItemRemoved(draftPos)
            hadDraft && next != null -> notifyItemChanged(draftPos, PAYLOAD_DRAFT)
        }
    }

    fun clearAll() {
        items.clear()
        draft = null
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size + if (draft != null) 1 else 0

    override fun getItemId(position: Int): Long =
        if (position < items.size) items[position].stableId else ChatItem.DRAFT_STABLE_ID

    override fun getItemViewType(position: Int): Int =
        if (position < items.size) TYPE_FINAL else TYPE_DRAFT

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_FINAL) {
            FinalVH(inflater.inflate(R.layout.item_bubble_final, parent, false))
        } else {
            DraftVH(inflater.inflate(R.layout.item_bubble_draft, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is FinalVH -> holder.bind(items[position], animateTxReveal = false)
            is DraftVH -> draft?.let { holder.bind(it) }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        when (holder) {
            is FinalVH -> holder.bind(items[position], animateTxReveal = payloads.contains(PAYLOAD_TRANSLATION))
            is DraftVH -> draft?.let { holder.bind(it) }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is DraftVH) holder.stopAnimations()
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is DraftVH) holder.stopAnimations()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is DraftVH) holder.startAnimations()
    }

    private fun formatHeader(
        wallTime: String,
        side: SpeakerSide?,
        langCode: String?,
        speakerLabel: String = "",
        headerHint: String? = null
    ): String = Companion.formatHeader(
        wallTime = wallTime,
        side = side,
        langCode = langCode,
        speakerLabel = speakerLabel,
        showSpeakerPrefix = showSpeakerPrefix,
        headerHint = headerHint
    )

    /**
     * 按说话人一侧配置气泡的左右对齐、外边距、时间戳对齐与漫画尖角背景。
     * 复用 ViewHolder 时只在样式键变化时重建 Drawable，避免高频刷新草稿时反复分配对象。
     */
    private fun applyComicBubbleStyle(
        rowRoot: LinearLayout,
        tvHeader: TextView,
        card: LinearLayout,
        side: SpeakerSide?,
        isDraft: Boolean,
        lastKey: String?
    ): String {
        val ctx = card.context
        val key = "${side?.name ?: "SINGLE"}:${if (isDraft) "D" else "F"}"
        val tailW = Ui.dim(ctx, R.dimen.bubble_tail_w)
        val sideInset = Ui.dim(ctx, R.dimen.bubble_side_inset)
        val baseTimePad = Ui.dp(ctx, 4f)
        val baseTimePadBottom = Ui.dp(ctx, 3f)

        val gravity = when (side) {
            SpeakerSide.B -> Gravity.END
            else -> Gravity.START
        }
        rowRoot.gravity = gravity

        when (side) {
            SpeakerSide.A -> tvHeader.setPaddingRelative(tailW + baseTimePad, 0, baseTimePad, baseTimePadBottom)
            SpeakerSide.B -> tvHeader.setPaddingRelative(baseTimePad, 0, tailW + baseTimePad, baseTimePadBottom)
            null -> tvHeader.setPaddingRelative(baseTimePad, 0, baseTimePad, baseTimePadBottom)
        }

        val lp = (card.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        when (side) {
            SpeakerSide.A -> {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.START
                lp.marginStart = 0
                lp.marginEnd = sideInset
            }
            SpeakerSide.B -> {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.END
                lp.marginStart = sideInset
                lp.marginEnd = 0
            }
            null -> {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.START
                lp.marginStart = 0
                lp.marginEnd = 0
            }
        }
        card.layoutParams = lp

        val tailSide = when (side) {
            SpeakerSide.A -> SpeechBubbleDrawable.TailSide.LEFT
            SpeakerSide.B -> SpeechBubbleDrawable.TailSide.RIGHT
            null -> SpeechBubbleDrawable.TailSide.NONE
        }
        if (key != lastKey) {
            val isSideB = side == SpeakerSide.B
            card.background = if (isDraft) {
                SpeechBubbleDrawable.draftBubble(ctx, tailSide, isSideB)
            } else {
                SpeechBubbleDrawable.finalBubble(ctx, tailSide, isSideB)
            }
            SpeechBubbleDrawable.applyContentPadding(card, tailSide)
            // 带尖角漫画气泡用精致 1dp 描边，避免系统矩形 Outline 投影裁切小箭头；
            // 单语全宽卡片保留原柔和抬升阴影。
            card.elevation = if (!isDraft && side == null) Ui.dim(ctx, R.dimen.elevation_bubble).toFloat() else 0f
        }
        return key
    }

    inner class FinalVH(view: View) : RecyclerView.ViewHolder(view) {
        private val rowRoot: LinearLayout = view.findViewById(R.id.bubbleRowRoot)
        private val tvTime: TextView = view.findViewById(R.id.tvTime)
        private val bubbleCard: LinearLayout = view.findViewById(R.id.bubbleCard)
        private val tvSource: TextView = view.findViewById(R.id.tvSource)
        private val boxTranslation: LinearLayout = view.findViewById(R.id.boxTranslation)
        private val divBubble: View = view.findViewById(R.id.divBubble)
        private val tvTranslation: TextView = view.findViewById(R.id.tvTranslation)
        private val btnRetryTx: TextView = view.findViewById(R.id.btnRetryTx)
        private var styleKey: String? = null

        fun bind(item: ChatItem.FinalItem, animateTxReveal: Boolean) {
            val ctx = itemView.context
            val side = item.route?.side
            styleKey = applyComicBubbleStyle(rowRoot, tvTime, bubbleCard, side, isDraft = false, lastKey = styleKey)
            divBubble.setBackgroundColor(
                Ui.color(ctx, if (side == SpeakerSide.B) R.color.divider_bubble_b else R.color.divider_hairline)
            )
            tvTime.text = formatHeader(item.wallTime, side, item.route?.detectedLang, item.line.speakerLabel)
            tvSource.text = item.line.text

            val hasTxContent = item.translating ||
                item.line.translation.isNotBlank() ||
                !item.error.isNullOrBlank() ||
                !item.warning.isNullOrBlank()

            if (!hasTxContent) {
                boxTranslation.visibility = View.GONE
                btnRetryTx.visibility = View.GONE
                item.translationRevealed = false
            } else {
                val shouldFadeIn = animateTxReveal && !item.translationRevealed && boxTranslation.visibility != View.VISIBLE
                boxTranslation.visibility = View.VISIBLE
                if (shouldFadeIn) {
                    boxTranslation.alpha = 0f
                    boxTranslation.animate().alpha(1f).setDuration(200L).start()
                } else {
                    boxTranslation.alpha = 1f
                }
                item.translationRevealed = true

                when {
                    !item.warning.isNullOrBlank() -> {
                        tvTranslation.setTextColor(Ui.color(ctx, R.color.status_loading))
                        tvTranslation.text = item.warning
                        val suggested = item.suggestedEngine
                        if (suggested != null) {
                            btnRetryTx.visibility = View.VISIBLE
                            btnRetryTx.text = "切到 NLLB 并翻译"
                            btnRetryTx.setOnClickListener { onSwitchEngineAndTranslate(item, suggested) }
                        } else {
                            btnRetryTx.visibility = View.GONE
                        }
                    }
                    !item.error.isNullOrBlank() -> {
                        tvTranslation.setTextColor(Ui.color(ctx, R.color.status_warning))
                        tvTranslation.text = "翻译失败：${item.error}"
                        btnRetryTx.visibility = View.VISIBLE
                        btnRetryTx.text = "重试翻译"
                        btnRetryTx.setOnClickListener { onRetryTranslate(item) }
                    }
                    item.translating && item.line.translation.isBlank() -> {
                        tvTranslation.setTextColor(Ui.color(ctx, R.color.text_muted))
                        tvTranslation.text = "翻译中…"
                        btnRetryTx.visibility = View.GONE
                    }
                    else -> {
                        tvTranslation.setTextColor(Ui.color(ctx, R.color.text_secondary))
                        val corr = item.line.correctedSource
                        tvTranslation.text = if (corr.isNotBlank() && corr.trim() != item.line.text.trim()) {
                            "${item.line.translation}\n· 纠错：$corr"
                        } else {
                            item.line.translation
                        }
                        btnRetryTx.visibility = View.GONE
                    }
                }
            }

            bubbleCard.setOnLongClickListener {
                onLongPress(item)
                true
            }
            bubbleCard.setOnClickListener(null)
            bubbleCard.isClickable = true
        }
    }

    inner class DraftVH(view: View) : RecyclerView.ViewHolder(view) {
        private val rowRoot: LinearLayout = view.findViewById(R.id.draftRowRoot)
        private val tvTime: TextView = view.findViewById(R.id.tvDraftTime)
        private val draftCard: LinearLayout = view.findViewById(R.id.draftCard)
        private val dotPulse: View = view.findViewById(R.id.dotDraftPulse)
        private val tvStatus: TextView = view.findViewById(R.id.tvDraftStatus)
        private val tvDraft: TextView = view.findViewById(R.id.tvDraftText)

        private var styleKey: String? = null
        private var pulseAnim: ObjectAnimator? = null
        private val blinkHandler = Handler(Looper.getMainLooper())
        private var cursorVisible = true
        private var latestText = ""

        private val blinkTick = object : Runnable {
            override fun run() {
                cursorVisible = !cursorVisible
                renderDraftText()
                blinkHandler.postDelayed(this, 520L)
            }
        }

        fun bind(item: ChatItem.DraftItem) {
            val ctx = itemView.context
            styleKey = applyComicBubbleStyle(rowRoot, tvTime, draftCard, item.speakerSide, isDraft = true, lastKey = styleKey)
            tvTime.text = formatHeader(item.wallTime, item.speakerSide, item.speakerLang, headerHint = item.headerHint)
            tvStatus.text = item.statusOverride?.takeIf { it.isNotBlank() } ?: if (item.text.isNotBlank() || item.speaking) {
                ctx.getString(R.string.draft_inferring)
            } else {
                ctx.getString(R.string.draft_listening)
            }
            latestText = item.text
            renderDraftText()
            startAnimations()
        }

        private fun renderDraftText() {
            val ctx = itemView.context
            val cursorColor = if (cursorVisible) Ui.color(ctx, R.color.cursor_blink) else 0x00000000
            val sb = SpannableStringBuilder()
            if (latestText.isNotEmpty()) {
                sb.append(latestText)
            }
            val start = sb.length
            sb.append("|")
            sb.setSpan(ForegroundColorSpan(cursorColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tvDraft.text = sb
        }

        fun startAnimations() {
            if (pulseAnim == null) {
                pulseAnim = ObjectAnimator.ofFloat(dotPulse, View.ALPHA, 1f, 0.25f, 1f).apply {
                    duration = 1400L
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            } else if (pulseAnim?.isRunning != true) {
                pulseAnim?.start()
            }
            blinkHandler.removeCallbacks(blinkTick)
            blinkHandler.postDelayed(blinkTick, 520L)
        }

        fun stopAnimations() {
            pulseAnim?.cancel()
            blinkHandler.removeCallbacks(blinkTick)
        }
    }

    companion object {
        private const val TYPE_FINAL = 0
        private const val TYPE_DRAFT = 1
        private const val PAYLOAD_TRANSLATION = "tx"
        private const val PAYLOAD_SPEAKER = "speaker"
        private const val PAYLOAD_DRAFT = "draft"

        private fun shortLangName(code: String?): String {
            if (code.isNullOrBlank()) return ""
            return LangPolicy.label(code).substringBefore(' ').ifBlank { code }
        }

        internal fun formatHeader(
            wallTime: String,
            side: SpeakerSide?,
            langCode: String?,
            speakerLabel: String = "",
            showSpeakerPrefix: Boolean = true,
            headerHint: String? = null
        ): String {
            val spk = speakerLabel.trim()
            if (side == null) {
                val hint = headerHint?.trim().orEmpty()
                val parts = ArrayList<String>(3)
                if (hint.isNotEmpty()) parts.add(hint)
                if (spk.isNotEmpty()) parts.add(spk)
                if (wallTime.isNotBlank()) parts.add(wallTime)
                return parts.joinToString(" · ")
            }
            val langName = shortLangName(langCode)
            val badge = when {
                showSpeakerPrefix && langName.isNotEmpty() -> "${side.name} · $langName"
                showSpeakerPrefix -> side.name
                langName.isNotEmpty() -> langName
                else -> side.name
            }
            if (spk.isEmpty()) {
                return if (side == SpeakerSide.B) "$wallTime · $badge" else "$badge · $wallTime"
            }
            return if (side == SpeakerSide.B) {
                "$wallTime · $badge · $spk"
            } else {
                "$badge · $spk · $wallTime"
            }
        }
    }
}

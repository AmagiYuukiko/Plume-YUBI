package com.yg.frenchasr.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.yg.frenchasr.R
import com.yg.frenchasr.core.LangPolicy
import com.yg.frenchasr.core.SessionSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SessionListAdapter(
    private val onSelect: (SessionSummary) -> Unit,
    private val onLongPress: (SessionSummary) -> Unit
) : RecyclerView.Adapter<SessionListAdapter.VH>() {

    private val items = ArrayList<SessionSummary>()
    private var activeSessionId: String = ""
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    fun submit(list: List<SessionSummary>, activeId: String) {
        items.clear()
        items.addAll(list)
        activeSessionId = activeId
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_session_row, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val card: View = view.findViewById(R.id.sessionCard)
        private val tvTitle: TextView = view.findViewById(R.id.tvSessionTitle)
        private val tvMeta: TextView = view.findViewById(R.id.tvSessionMeta)

        fun bind(s: SessionSummary) {
            val active = s.id == activeSessionId
            card.setBackgroundResource(if (active) R.drawable.bg_card_model_active else R.drawable.bg_card_surface)
            tvTitle.text = s.title
            val stamp = if (s.updatedAtMs > 0L) timeFmt.format(Date(s.updatedAtMs)) else ""
            val modeTag = if (s.bilingualMode) {
                val a = LangPolicy.label(s.langA).substringBefore(' ')
                val b = LangPolicy.label(s.langB).substringBefore(' ')
                "$a ⇄ $b"
            } else {
                "单语"
            }
            tvMeta.text = "$stamp · ${s.turnCount} 句 · $modeTag"

            card.setOnClickListener { onSelect(s) }
            card.setOnLongClickListener {
                onLongPress(s)
                true
            }
        }
    }
}

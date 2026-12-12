package com.yg.frenchasr.core

import java.util.Locale

/** 一条定稿（时间轴以整段录音起点为 0） */
data class FinalLine(
    val id: String,
    val startSec: Double,
    val endSec: Double,
    val text: String,
    val translation: String = "",
    val correctedSource: String = "",
    val model: String = "",
    val language: String = "",
    val inferMs: Long = 0,
    /** 双语对话：这条译文的语种（空 = 单语模式） */
    val targetLang: String = "",
    /** 双语对话：说话人一侧，`"A"` / `"B"`（空 = 单语模式） */
    val speakerSide: String = "",
    /** 说话人分离标签，如 `"S1"` / `"S2"`（空 = 未标注） */
    val speakerLabel: String = ""
)

object SrtExport {

    fun ts(sec: Double): String {
        val s = if (sec.isNaN() || sec < 0) 0.0 else sec
        val totalMs = Math.round(s * 1000.0)
        val h = totalMs / 3_600_000
        val m = (totalMs % 3_600_000) / 60_000
        val s2 = (totalMs % 60_000) / 1000
        val ms = totalMs % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s2, ms)
    }

    /** 双语字幕：原文一行、译文一行（无译文时只出原文） */
    fun toSrt(lines: List<FinalLine>, bilingual: Boolean = true): String {
        val sb = StringBuilder()
        var n = 0
        for (l in lines) {
            val src = l.text.trim()
            if (src.isEmpty()) continue
            n++
            sb.append(n).append('\n')
            sb.append(ts(l.startSec)).append(" --> ").append(ts(l.endSec)).append('\n')
            val label = l.speakerLabel.trim()
            if (label.isNotEmpty()) sb.append('[').append(label).append("] ")
            sb.append(src).append('\n')
            if (bilingual && l.translation.isNotBlank()) sb.append(l.translation.trim()).append('\n')
            sb.append('\n')
        }
        return sb.toString()
    }

    fun toTxt(lines: List<FinalLine>, bilingual: Boolean = true, header: String = ""): String {
        val sb = StringBuilder()
        if (header.isNotBlank()) {
            sb.append(header.trim()).append('\n')
            sb.append("-".repeat(48)).append('\n')
        }
        for (l in lines) {
            val src = l.text.trim()
            if (src.isEmpty()) continue
            sb.append('[').append(ts(l.startSec).substring(3, 8)).append(" - ")
                .append(ts(l.endSec).substring(3, 8)).append("] ")
            val label = l.speakerLabel.trim()
            if (label.isNotEmpty()) sb.append('[').append(label).append("] ")
            sb.append(src)
            if (l.model.isNotBlank()) sb.append("  (").append(l.model).append(" · ").append(l.language).append(')')
            sb.append('\n')
            if (bilingual && l.translation.isNotBlank()) sb.append("    → ").append(l.translation.trim()).append('\n')
        }
        if (n0(lines) == 0) sb.append("(空)\n")
        return sb.toString()
    }

    private fun n0(lines: List<FinalLine>): Int = lines.count { it.text.isNotBlank() }
}

object Fmt {
    fun rtf(ms: Long, audioSec: Double): String {
        if (audioSec <= 0.0 || ms <= 0) return "—"
        return String.format(Locale.US, "%.3f", ms / 1000.0 / audioSec)
    }

    fun mb(bytes: Long): String = String.format(Locale.US, "%.0f MB", bytes / 1048576.0)

    fun speed(bytesPerSec: Double): String = when {
        bytesPerSec <= 0 -> "—"
        bytesPerSec >= 1048576 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1048576.0)
        else -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
    }

    fun clock(sec: Double): String {
        val t = Math.max(0, Math.round(sec))
        return String.format(Locale.US, "%02d:%02d", t / 60, t % 60)
    }
}

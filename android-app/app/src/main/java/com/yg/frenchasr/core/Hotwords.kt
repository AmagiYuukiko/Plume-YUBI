package com.yg.frenchasr.core

/**
 * 对话提示词 → 热词串。
 * 与桌面端 app/main.py::hotwords_from_prompt 同一套规则：
 * 按中英文标点/换行切分，丢掉太长、含中文、词数过多或过短的片段，去重后用逗号连接。
 */
object Hotwords {

    const val MAX_WORDS = 60
    private const val MAX_SEGMENT_LEN = 40
    private const val MAX_TOKENS = 4
    private val SPLIT = Regex("[；;，,：:\\n\\t、]+")
    private val CJK = Regex("[\\u4e00-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]")

    fun list(prompt: String): List<String> {
        if (prompt.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        outer@ for (raw in SPLIT.split(prompt)) {
            // 一段里夹着中文时，把中文当分隔符切掉，保留两侧的拉丁文片段
            // 例：「AMM 与 Sherpa-ONNX」→ AMM / Sherpa-ONNX
            val parts = if (CJK.containsMatchIn(raw)) CJK.split(raw) else listOf(raw)
            for (part in parts) {
                val seg = part.trim().trim('.', '。', '"', '\'', '《', '》', '(', ')', '（', '）')
                if (seg.length < 2 || seg.length > MAX_SEGMENT_LEN) continue
                if (seg.split(Regex("\\s+")).size > MAX_TOKENS) continue
                out.add(seg)
                if (out.size >= MAX_WORDS) break@outer
            }
        }
        return out.toList()
    }

    fun extract(prompt: String): String = list(prompt).joinToString(",")

    fun count(prompt: String): Int = list(prompt).size
}

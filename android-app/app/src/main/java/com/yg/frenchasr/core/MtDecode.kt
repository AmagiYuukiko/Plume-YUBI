package com.yg.frenchasr.core

import java.util.Locale

/**
 * 端侧机器翻译（OPUS-MT / NLLB）的纯 Kotlin 解码辅助逻辑：
 *  - Flores-200 语言码映射（支撑 NLLB 双向语对）
 *  - 逗号/分句切分与拼接（避免长句贪心解码中途 EOS 丢后半句）
 *  - 单 token O(1) 早停判定（句末标点 `。./？?/！!` 与 ASS 标签 `{`）
 *  - 译文清洗（去除 `{...}` ASS 字幕标签与多余标点空白）
 *  - 重复惩罚 argmax 与首步 top-3 索引提取（O(N) 无全词表装箱排序）
 */
object MtDecode {

    const val DEFAULT_SRC_LANG = "fra_Latn"
    const val DEFAULT_TGT_LANG = "zho_Hans"
    const val MIN_EARLY_STOP_TOKENS = 4
    const val REPEAT_WINDOW = 8
    const val REPEAT_PENALTY = 1.15f

    enum class StopReason(val tag: String) {
        PUNCT("punct"),
        ASS("ass"),
    }

    /** 单个 KV-cache 张量绑定：step 0 输出名 → step>=1 输入名 → step>=1 输出名（cross 为 null）。 */
    data class KvBinding(
        val layer: Int,
        val role: String,
        val kind: String,
        val initOutputName: String,
        val pastInputName: String,
        val pastOutputName: String?,
    )

    /**
     * KV-cache 两阶段解码器张量映射计划：
     *  - [selfBindings]：解码器自注意力 KV，step 0 由 `decoder_init` 产出，后续每步由 `decoder_past` 增量更新；
     *  - [crossBindings]：交叉注意力 KV，仅 step 0 由 `decoder_init` 计算一次，后续所有 step 零重算复用。
     */
    data class KvCachePlan(
        val numLayers: Int,
        val selfBindings: List<KvBinding>,
        val crossBindings: List<KvBinding>,
        val initLogitsName: String = "logits",
        val pastLogitsName: String = "logits",
        val needsEncoderHiddenStatesInPast: Boolean = false,
    ) {
        val totalSlots: Int get() = selfBindings.size + crossBindings.size
    }

    private val PRESENT_KV_REGEX = Regex("^present\\.(\\d+)\\.(decoder|encoder)\\.(key|value)$")
    private val PAST_KV_REGEX = Regex("^past_key_values\\.(\\d+)\\.(decoder|encoder)\\.(key|value)$")

    /**
     * 解析并校验 `decoder_init` / `decoder_past` 的 HuggingFace/Optimum KV-cache 输入输出映射。
     */
    fun planKvCache(
        initOutputs: Set<String>,
        pastInputs: Set<String>,
        pastOutputs: Set<String>,
    ): KvCachePlan {
        require("decoder_input_ids" in pastInputs) { "decoder_past 缺少必填输入 decoder_input_ids" }
        require("encoder_attention_mask" in pastInputs) { "decoder_past 缺少必填输入 encoder_attention_mask" }
        require("logits" in initOutputs) { "decoder_init 缺少 logits 输出" }
        require("logits" in pastOutputs) { "decoder_past 缺少 logits 输出" }

        for (name in pastInputs) {
            if (name.startsWith("past_key_values.")) {
                require(PAST_KV_REGEX.matches(name)) { "无法解析 KV 输入名：$name" }
            }
        }
        for (name in pastOutputs) {
            if (name.startsWith("present.")) {
                require(PRESENT_KV_REGEX.matches(name)) { "无法解析 decoder_past KV 输出名：$name" }
            }
        }

        val selfBindings = ArrayList<KvBinding>()
        val crossBindings = ArrayList<KvBinding>()
        val matchedPastInputs = HashSet<String>()
        val matchedSelfPastOutputs = HashSet<String>()

        for (outName in initOutputs) {
            if (outName == "logits") continue
            val m = PRESENT_KV_REGEX.matchEntire(outName)
                ?: throw IllegalArgumentException("无法解析 decoder_init 输出名：$outName")
            val layer = m.groupValues[1].toInt()
            val role = m.groupValues[2]
            val kind = m.groupValues[3]
            val pastIn = "past_key_values.$layer.$role.$kind"
            require(pastIn in pastInputs) { "decoder_past 缺少与 $outName 对应的输入 $pastIn" }
            matchedPastInputs.add(pastIn)

            if (role == "decoder") {
                val pastOut = "present.$layer.decoder.$kind"
                require(pastOut in pastOutputs) { "decoder_past 缺少自注意力更新输出 $pastOut" }
                matchedSelfPastOutputs.add(pastOut)
                selfBindings.add(KvBinding(layer, role, kind, outName, pastIn, pastOut))
            } else {
                val pastOut = "present.$layer.encoder.$kind".takeIf { it in pastOutputs }
                crossBindings.add(KvBinding(layer, role, kind, outName, pastIn, pastOut))
            }
        }

        for (inName in pastInputs) {
            if (inName.startsWith("past_key_values.")) {
                require(inName in matchedPastInputs) { "decoder_past 存在未由 decoder_init 产出的多余输入 $inName" }
            }
        }
        for (outName in pastOutputs) {
            val m = PRESENT_KV_REGEX.matchEntire(outName) ?: continue
            if (m.groupValues[2] == "decoder") {
                require(outName in matchedSelfPastOutputs) { "decoder_past 存在多余自注意力输出 $outName" }
            }
        }

        require(selfBindings.isNotEmpty() && crossBindings.isNotEmpty()) {
            "KV-cache 绑定为空（self=${selfBindings.size}, cross=${crossBindings.size}）"
        }

        val maxLayer = maxOf(selfBindings.maxOf { it.layer }, crossBindings.maxOf { it.layer })
        val numLayers = maxLayer + 1
        val selfKeys = selfBindings.map { it.layer to it.kind }.toSet()
        val crossKeys = crossBindings.map { it.layer to it.kind }.toSet()
        for (layer in 0 until numLayers) {
            for (kind in listOf("key", "value")) {
                require((layer to kind) in selfKeys) { "缺少第 $layer 层 decoder.$kind 自注意力 KV" }
                require((layer to kind) in crossKeys) { "缺少第 $layer 层 encoder.$kind 交叉注意力 KV" }
            }
        }

        val order = compareBy<KvBinding>({ it.layer }, { if (it.kind == "key") 0 else 1 })
        return KvCachePlan(
            numLayers = numLayers,
            selfBindings = selfBindings.sortedWith(order),
            crossBindings = crossBindings.sortedWith(order),
            needsEncoderHiddenStatesInPast = "encoder_hidden_states" in pastInputs,
        )
    }

    /** 标准语言码 → NLLB Flores-200 token 映射表（覆盖双语模式常用语种） */
    val NLLB_LANGS: Map<String, String> = mapOf(
        "fr" to "fra_Latn",
        "zh" to "zho_Hans",
        "en" to "eng_Latn",
        "de" to "deu_Latn",
        "es" to "spa_Latn",
        "ja" to "jpn_Jpan",
        "ko" to "kor_Hang",
        "it" to "ita_Latn",
        "pt" to "por_Latn",
        "nl" to "nld_Latn",
        "pl" to "pol_Latn",
        "el" to "ell_Grek",
        "vi" to "vie_Latn",
        "ar" to "arb_Arab",
    )

    private val ZH_HANT_CODES = setOf("zh-tw", "zh_tw", "zh-hk", "zh_hk", "zh-mo", "zh_mo", "zh-hant", "zh_hant")
    private val NO_SPACE_NLLB_SCRIPTS = setOf("zho_Hans", "zho_Hant", "jpn_Jpan")
    private val FLORES_REGEX = Regex("^[a-z]{3}_[A-Z][a-z]{3}$")
    private val CLAUSE_SPLIT_REGEX = Regex("(?:(?<=[,;:])\\s+|(?<=[，；：])\\s*)")
    private val ASS_BLOCK_REGEX = Regex("\\{[^{}]*\\}")
    private val WHITESPACE_REGEX = Regex("\\s+")

    /** 将 ISO 639-1 / BCP-47 或 Flores-200 语言码解析为 NLLB token；无法识别返回 null。 */
    fun toNllbLang(code: String?): String? {
        val trimmed = code?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("auto", ignoreCase = true)) return null
        val lower = trimmed.lowercase(Locale.US)
        if (lower in ZH_HANT_CODES) return "zho_Hant"
        NLLB_LANGS[lower]?.let { return it }
        if (FLORES_REGEX.matches(trimmed)) return trimmed
        val base = lower.substringBefore('-').substringBefore('_')
        return NLLB_LANGS[base]
    }

    /** 解析语言码并在空值或未知语言码时回落到 [fallback]。 */
    fun resolveNllbLang(code: String?, fallback: String): String = toNllbLang(code) ?: fallback

    /** 判断最新生成的单 token 是否触发早停（O(1)，无需全量重解码）。 */
    fun shouldStopOnToken(tokenText: String, outputCount: Int): StopReason? {
        if (tokenText.contains('{')) return StopReason.ASS
        if (outputCount > MIN_EARLY_STOP_TOKENS) {
            val trimmed = tokenText.trimEnd()
            if (trimmed.isNotEmpty()) {
                val last = trimmed.last()
                if (last == '。' || last == '.' || last == '？' || last == '?' || last == '！' || last == '!') {
                    return StopReason.PUNCT
                }
            }
        }
        return null
    }

    /** 清洗输出里的 ASS 字幕标签 `{...}`、截断残留 `{`、多余空白及首尾悬空标点。 */
    fun cleanOutput(raw: String): String {
        var out = ASS_BLOCK_REGEX.replace(raw, "")
        // 截断点常正落在 '{' 上（"... 举行 {\"），这不是闭合标签，正则匹配不到，单独砍掉。
        val brace = out.indexOf('{')
        if (brace >= 0) out = out.substring(0, brace)
        out = WHITESPACE_REGEX.replace(out.replace("}", " "), " ")
        return out.trim { it.isWhitespace() || it == ',' || it == '，' || it == '、' || it == '-' }
    }

    /**
     * 按逗号/分号/冒号把长句切成分句。
     *
     * 过短的片段（< [minLen] 字符）与下一段合并，避免把 `Oui,` 拆出来单独译。
     * 全角 `，；：` 允许紧邻后文无空格切分（适配中文源文），ASCII `,;:` 要求后跟空白以免误切 `1,5` / `14:30`。
     */
    fun splitClauses(text: String, minLen: Int = 12): List<String> {
        val parts = CLAUSE_SPLIT_REGEX.split(text).filter { it.isNotBlank() }
        if (parts.size <= 1) return listOf(text)
        val merged = ArrayList<String>(parts.size)
        for (p in parts) {
            if (merged.isNotEmpty() && merged.last().length < minLen) {
                val prev = merged.last().trimEnd()
                val next = p.trimStart()
                val sep = if (prev.endsWith('，') || prev.endsWith('；') || prev.endsWith('：')) "" else " "
                merged[merged.size - 1] = prev + sep + next
            } else {
                merged.add(p)
            }
        }
        return if (merged.isEmpty()) listOf(text) else merged
    }

    /** 拼接分句译文：CJK 无空格文字直接拼接，拉丁/空格分词语言按空格拼接。 */
    fun joinClauses(parts: List<String>, tgtLang: String = DEFAULT_TGT_LANG): String {
        val nonBlank = parts.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return ""
        if (nonBlank.size == 1) return nonBlank[0]
        val resolvedTgt = resolveNllbLang(tgtLang, DEFAULT_TGT_LANG)
        val sep = if (resolvedTgt in NO_SPACE_NLLB_SCRIPTS) "" else " "
        return nonBlank.joinToString(sep)
    }

    /** 对最近 [REPEAT_WINDOW] 个 token 原地施加 ÷[REPEAT_PENALTY] 重复惩罚并返回 argmax 下标。 */
    fun applyRepeatPenaltyAndArgmax(
        logits: FloatArray,
        recentOutputs: List<Long>,
        vocabSize: Int = logits.size,
    ): Int {
        val limit = minOf(vocabSize, logits.size)
        if (limit <= 0) return 0
        val start = maxOf(0, recentOutputs.size - REPEAT_WINDOW)
        for (k in start until recentOutputs.size) {
            val t = recentOutputs[k].toInt()
            if (t in 0 until limit) {
                logits[t] = if (logits[t] > 0f) logits[t] / REPEAT_PENALTY else logits[t] * REPEAT_PENALTY
            }
        }
        var best = 0
        for (i in 1 until limit) {
            if (logits[i] > logits[best]) best = i
        }
        return best
    }

    /** O(N) 扫描获取前 3 大 logit 索引（避免 256k 词表全量装箱排序）。 */
    fun top3Indices(logits: FloatArray, vocabSize: Int = logits.size): IntArray {
        val limit = minOf(vocabSize, logits.size)
        if (limit <= 0) return IntArray(0)
        var i0 = -1
        var i1 = -1
        var i2 = -1
        var v0 = Float.NEGATIVE_INFINITY
        var v1 = Float.NEGATIVE_INFINITY
        var v2 = Float.NEGATIVE_INFINITY
        for (i in 0 until limit) {
            val v = logits[i]
            if (v > v0) {
                i2 = i1; v2 = v1
                i1 = i0; v1 = v0
                i0 = i; v0 = v
            } else if (v > v1) {
                i2 = i1; v2 = v1
                i1 = i; v1 = v
            } else if (v > v2) {
                i2 = i; v2 = v
            }
        }
        val count = (if (i0 >= 0) 1 else 0) + (if (i1 >= 0) 1 else 0) + (if (i2 >= 0) 1 else 0)
        val out = IntArray(count)
        var p = 0
        if (i0 >= 0) out[p++] = i0
        if (i1 >= 0) out[p++] = i1
        if (i2 >= 0) out[p] = i2
        return out
    }
}

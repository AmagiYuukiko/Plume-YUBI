package com.yg.frenchasr.core

import java.util.Locale

/**
 * 识别结果后处理：标点与数字规范化（纯 Kotlin，无 Android 依赖，可单测）。
 *
 * sherpa-onnx 上这几种模型的「原生排版能力」差别很大：
 *  - Cohere 自带 `usePunct`，标点、大小写都是它辛苦算出来的，后处理**一个字都不该改**；
 *  - Canary / Whisper / Qwen 常吐「没有标点的裸文本」（尤其短句、中文、法语数字），
 *    或者吐出 `100 %`、`14 h 30`、`3 , 14` 这种西班牙/法语混排的空格。
 *
 * 所以 [normalize] 分两条路：
 *  - [ModelKind.COHERE]：只做安全空白清理（多余空格、汉字之间的空格、全角标点旁的空格），
 *    绝不新增/替换任何标点；
 *  - 其余（CANARY / QWEN / WHISPER / `null`）：中文去字间空格 + 数字单位归一 + 标点间距 +
 *    句首大写 + 补终止标点（统一按「是否中日文为主」选择 `。` 或 `.`）。
 */
object TextNormalize {

    // ---- 空白 / 标点相关正则 ----

    /** 连续空白（含全角不换行空格、窄不换行空格）压成一个半角空格。 */
    private val SPACE_RUN = Regex("[ \\t\\r\\n\\u00A0\\u202F]+")

    /** ASCII 逗号/句号前的多余空格（「hello , world」→「hello, world」）。 */
    private val SPACE_BEFORE_COMMA_DOT = Regex("""\s+([,.])""")

    /** 全角标点前的空格（「你好 ，世界」→「你好，世界」，标点本身不动）。 */
    private val FULLWIDTH_BEFORE = Regex("""\s*([，。、；：？！「」『』（）])""")

    /** 全角标点后紧跟汉字时的空格（「你好， 世界」→「你好，世界」）。 */
    private val FULLWIDTH_AFTER_CJK = Regex(
        """([，。、；：？！」』）])\s*(?=[\u3005-\u3007\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF])"""
    )

    /** 全部「前面不该有空格」的标点（含全角）。 */
    private val SPACE_BEFORE_TIGHT_PUNCT = Regex("""\s+([,.。，、：；？！])""")

    /** 数字与紧跟的百分号/货币/度数之间不留空格：「100 %」→「100%」、「25 €」→「25€」。 */
    private val DIGIT_UNIT_GAP = Regex("""(\d)\s+(?=[%‰°€$£¥])""")

    /** 数字之间的逗号去空格：「3 , 14」→「3,14」。 */
    private val DIGIT_COMMA_GAP = Regex("""(\d)\s*,\s*(?=\d)""")

    /** 数字之间的小数点去空格：「3 . 14」→「3.14」。 */
    private val DIGIT_DOT_GAP = Regex("""(\d)\s*\.\s*(?=\d)""")

    /** 法语的钟点写法：「14 h 30」→「14h30」。 */
    private val FR_CLOCK_GAP = Regex("""(\d)\s+([hH])\s+(\d)""")

    /**
     * 法语在 `? ! ; :` 前留一个空格（「Vraiment?」→「Vraiment ?」）。
     * 排除 `http://` 这类协议里的冒号（后面跟 `/` 或 `\`），也排除数字后面（「14:30」）。
     */
    private val FR_SPACE_BEFORE = Regex("""(?<=[^\s\d])\s*([?!;:])(?![/\\])""")

    /** 左括号后不留空格。 */
    private val SPACE_AFTER_OPEN = Regex("""\(\s+""")

    /** 右括号前不留空格。 */
    private val SPACE_BEFORE_CLOSE = Regex("""\s+\)""")

    // ---- URL / 邮箱保护 ----

    /** 链接与邮箱：这些内容里的 `:` `?` `,` `.` 一律不许动。 */
    private val URL_OR_EMAIL = Regex(
        """(?:https?://|www\.)[^\s，。；：！？、（）「」『』]+|[\w.%+-]+@[\w.-]+\.[A-Za-z]{2,}"""
    )

    /** 从链接尾巴上剥下来的、其实属于句子的标点。 */
    private const val URL_TRAILING = ".,;:!?)]}\"'"

    /** 掩码标记，包住 `\u0001<序号>\u0001`；它不是空白、不是字母、不是汉字，能安全穿过所有步骤。 */
    private const val MASK = '\u0001'

    private val MASK_TOKEN = Regex("\u0001(\\d+)\u0001")

    // ---- 终止标点 ----

    /** 已经算「有结尾」的字符：再补一个就成了 `Done..`。 */
    private const val TERMINAL = ".!?…。！？:;»\"”'）)」』】"

    /** 中日文为主的判定语言集合。 */
    private val CJK_LANGS = setOf("zh", "ja")

    // ------------------------------------------------------------------ 主入口

    /**
     * 后处理一条识别结果。
     *
     * @param text 原始识别文本（可带换行/多空格，内部会压缩）
     * @param language 语言码（`fr` / `en` / `zh` / `ja` …），空串表示未知
     * @param kind 产出这条文本的模型；[ModelKind.COHERE] 走只清理不改写的直通分支
     * @return 规范化后的文本；输入空白时返回空串
     */
    fun normalize(text: String, language: String = "", kind: ModelKind? = null): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        var s = SPACE_RUN.replace(trimmed, " ").trim()
        if (s.isEmpty()) return ""
        val lang = baseLang(language)

        // Cohere 自带 usePunct、云端识别自带完整标点：只许做安全空白清理，绝不加/改标点
        if (kind == ModelKind.COHERE || kind == ModelKind.CLOUD) return cohereSafe(s, lang)

        val cjkDominant = isCjkDominant(s, language)

        // 先把链接/邮箱藏起来，后面所有针对 ":?,.!" 的规则都碰不到它们
        val protected = ArrayList<String>(2)
        s = mask(s, protected)

        s = removeCjkSpaces(s)
        s = normalizeNumbers(s, lang)
        s = normalizePunctuation(s, lang)
        if (cjkDominant) {
            s = asciiToFullWidth(s)
            // 半角转全角之后可能又露出「空格 + 全角标点」，再收一次
            s = FULLWIDTH_BEFORE.replace(s, "$1")
            s = FULLWIDTH_AFTER_CJK.replace(s, "$1")
        }
        if (!cjkDominant) s = capitalizeStart(s)
        s = unmask(s, protected)
        s = ensureTerminal(s, cjkDominant)
        return s.trim()
    }

    /**
     * 是不是「中日文为主」：语言码是 `zh` / `ja` 直接算；
     * 否则看字数——汉字（含假名）数量 ≥ 拉丁字母数量且至少有 1 个汉字。
     */
    fun isCjkDominant(text: String, language: String = ""): Boolean {
        if (baseLang(language) in CJK_LANGS) return true
        var cjk = 0
        var latin = 0
        for (c in text) {
            if (isCjk(c)) {
                cjk++
            } else if (c.isLetter()) {
                latin++
            }
        }
        return cjk > 0 && cjk >= latin
    }

    /** 汉字 / 假名（不含谚文：韩语照旧用 `.` 收尾）。 */
    private fun isCjk(c: Char): Boolean {
        val code = c.code
        return (code in 0x3005..0x3007) ||   // 々 〆 〇
            (code in 0x3040..0x30FF) ||      // 平假名 / 片假名
            (code in 0x31F0..0x31FF) ||      // 片假名扩展
            (code in 0x3400..0x4DBF) ||      // CJK 扩展 A
            (code in 0x4E00..0x9FFF) ||      // CJK 基本区
            (code in 0xF900..0xFAFF)         // CJK 兼容
    }

    /** `zh-Hans` / `pt_BR` 这类写法只取主语言。 */
    private fun baseLang(language: String): String {
        val clean = language.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return ""
        return clean.substringBefore('-').substringBefore('_')
    }

    // ------------------------------------------------------------------ Cohere 直通

    /**
     * Cohere 分支：只清理空白。
     * 不加句号、不补空格、不转全角——它自己算出来的标点必须原样保留。
     */
    private fun cohereSafe(text: String, lang: String): String {
        var s = removeCjkSpaces(text)
        // 非法语才顺手清掉逗号/句号前的空格（法语本来也不该有，但保持「最小改动」原则）
        if (lang != "fr") s = SPACE_BEFORE_COMMA_DOT.replace(s, "$1")
        s = FULLWIDTH_BEFORE.replace(s, "$1")
        s = FULLWIDTH_AFTER_CJK.replace(s, "$1")
        return s.trim()
    }

    // ------------------------------------------------------------------ 各步骤

    /** 去掉两个汉字之间的空格：「你 好 世 界」→「你好世界」，但与拉丁词相邻的空格保留。 */
    private fun removeCjkSpaces(text: String): String {
        if (text.length < 3) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == ' ') {
                val prev = out.lastOrNull()
                val next = text.getOrNull(i + 1)
                if (prev != null && next != null && isCjk(prev) && isCjk(next)) {
                    i++
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** 数字与单位的空格归一（法语多一条「14 h 30」）。 */
    private fun normalizeNumbers(text: String, lang: String): String {
        var s = DIGIT_UNIT_GAP.replace(text, "$1")
        s = DIGIT_COMMA_GAP.replace(s, "$1,")
        s = DIGIT_DOT_GAP.replace(s, "$1.")
        if (lang == "fr") s = FR_CLOCK_GAP.replace(s, "$1$2$3")
        return s
    }

    /** 标点周围的空格。 */
    private fun normalizePunctuation(text: String, lang: String): String {
        // 逗号/句号这类「前面不留空格」（全角半角都在内，只删空格不换字符）
        var s = SPACE_BEFORE_TIGHT_PUNCT.replace(text, "$1")
        if (lang == "fr") s = FR_SPACE_BEFORE.replace(s, " $1")
        s = SPACE_AFTER_OPEN.replace(s, "(")
        s = SPACE_BEFORE_CLOSE.replace(s, ")")
        s = FULLWIDTH_BEFORE.replace(s, "$1")
        s = FULLWIDTH_AFTER_CJK.replace(s, "$1")
        return s
    }

    /**
     * 中日文为主时，把紧贴汉字的半角 `,` `?` `!`（以及句末的 `.`）换成全角。
     * 数字之间的 `.` `,`（`3.14`、`1,000`）和链接里的标点不动。
     */
    private fun asciiToFullWidth(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        for (i in text.indices) {
            val c = text[i]
            if (c != ',' && c != '?' && c != '!' && c != '.') {
                out.append(c)
                continue
            }
            val prev = prevChar(text, i)
            val next = nextChar(text, i)
            // 数字里的小数点/千分位：别动
            if (prev != null && next != null && prev.isDigit() && next.isDigit()) {
                out.append(c)
                continue
            }
            val nearCjk = (prev != null && isCjk(prev)) || (next != null && isCjk(next))
            if (!nearCjk) {
                out.append(c)
                continue
            }
            when (c) {
                ',' -> out.append('，')
                '?' -> out.append('？')
                '!' -> out.append('！')
                else -> {
                    // 句号：只在后面不再是字母/数字时转（避免毁掉「a.b@c.com」这类残留）
                    val tailOk = next == null || !next.isLetterOrDigit()
                    out.append(if (tailOk) '。' else c)
                }
            }
        }
        return out.toString()
    }

    private fun prevChar(text: String, index: Int): Char? {
        var i = index - 1
        while (i >= 0) {
            val c = text[i]
            if (c != ' ') return c
            i--
        }
        return null
    }

    private fun nextChar(text: String, index: Int): Char? {
        var i = index + 1
        while (i < text.length) {
            val c = text[i]
            if (c != ' ') return c
            i++
        }
        return null
    }

    /** 句首大写（拉丁文为主时；法语的重音小写 `é` `à` `ç` 也要能变 `É` `À` `Ç`）。 */
    private fun capitalizeStart(text: String): String {
        val idx = text.indexOfFirst { it.isLetter() }
        if (idx < 0) return text
        val prefix = text.take(idx)
        // 开头是链接/邮箱（掩码）或者是数字（「100 % de …」）时不动，免得把句中词大写
        if (prefix.any { it == MASK || it.isDigit() }) return text
        val rest = text.substring(idx)
        if (rest.startsWith("http://", ignoreCase = true) ||
            rest.startsWith("https://", ignoreCase = true) ||
            rest.startsWith("www.", ignoreCase = true)
        ) {
            return text
        }
        val first = text[idx]
        if (!first.isLowerCase()) return text
        return text.substring(0, idx) + first.uppercaseChar() + text.substring(idx + 1)
    }

    /** 没结尾就补一个：中日文 `。`，其余 `.`。太短的（如「OK」）和纯数字/符号（如「3.14」「100%」）不补。 */
    private fun ensureTerminal(text: String, cjkDominant: Boolean): String {
        val s = text.trim()
        if (s.isEmpty()) return s
        if (!s.any { it.isLetter() }) return s
        val cjkCount = s.count { isCjk(it) }
        if (s.length < 4 && cjkCount < 2) return s
        if (s.last() in TERMINAL) return s
        return s + if (cjkDominant) "。" else "."
    }

    // ------------------------------------------------------------------ 掩码

    /** 把链接/邮箱替换成不会被动到的占位符，尾巴上的标点留在原文里。 */
    private fun mask(text: String, store: MutableList<String>): String {
        if (!URL_OR_EMAIL.containsMatchIn(text)) return text
        return URL_OR_EMAIL.replace(text) { m ->
            var whole = m.value
            val tail = StringBuilder()
            while (whole.isNotEmpty() && whole.last() in URL_TRAILING) {
                tail.insert(0, whole.last())
                whole = whole.dropLast(1)
            }
            if (whole.length <= 3) {
                m.value
            } else {
                store.add(whole)
                "$MASK${store.size - 1}$MASK$tail"
            }
        }
    }

    private fun unmask(text: String, store: List<String>): String {
        if (store.isEmpty()) return text
        return MASK_TOKEN.replace(text) { m ->
            store.getOrElse(m.groupValues[1].toIntOrNull() ?: -1) { "" }
        }
    }
}

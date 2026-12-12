package com.yg.frenchasr.core

import java.util.Locale

/**
 * 双语双向对话的纯逻辑层（零 Android 依赖，可直接 JVM 单测）。
 *
 * 两种交互形态由 ASR 模型能力决定：
 *  - [BilingualInteraction.AUTO_DETECT]：模型本身支持多语自动检测（Qwen3 / Whisper），
 *    持续听，识别出单句后自动判别这句属于语言 A 还是 B，再路由到互译方向；
 *  - [BilingualInteraction.DUAL_BUTTON]：模型同一时间只能锁单语（Cohere / Canary），
 *    用「面对面双人按钮」：谁说话就按谁的按钮，语种由按钮决定。
 *
 * 翻译引擎方向兼容性也在这里兜住：本地 OPUS-MT 只做了 fr→zh 单向，
 * 其余引擎（NLLB / Gemini / Google / MyMemory）都是任意 A↔B。
 */
enum class BilingualInteraction { AUTO_DETECT, DUAL_BUTTON }

/** 说话人一侧：A = [BilingualConfig.langA]，B = [BilingualConfig.langB] */
enum class SpeakerSide { A, B }

/** 双语对话配置（默认 中文 ↔ 法语） */
data class BilingualConfig(
    val enabled: Boolean = false,
    val langA: String = "zh",
    val langB: String = "fr"
)

/**
 * 一次路由决策。
 * [detectionSource] 取值见 [BilingualRouter.SOURCE_MANUAL] / [SOURCE_ASR] / [SOURCE_SCRIPT] /
 * [SOURCE_LEXICAL] / [SOURCE_FALLBACK]，方便 UI 上打「自动识别 / 手动指定」标记。
 */
data class RouteDecision(
    val side: SpeakerSide,
    val detectedLang: String,
    val targetLang: String,
    val detectionSource: String,
    val translationSupported: Boolean,
    val warning: String? = null,
    val suggestedEngine: String? = null
)

/** 翻译引擎对某个方向的兼容结果 */
data class EngineSupport(
    val supported: Boolean,
    val warning: String? = null,
    val suggestedEngine: String? = null
)

object BilingualRouter {

    const val SOURCE_MANUAL = "manual"
    const val SOURCE_ASR = "asr"
    const val SOURCE_SCRIPT = "script"
    const val SOURCE_LEXICAL = "lexical"
    const val SOURCE_FALLBACK = "fallback"

    /** OPUS 单向限制的统一提示语（UI 直接展示，勿随意改文案） */
    const val OPUS_WARNING = "OPUS 仅支持法→中，请切 NLLB 或云端翻译"

    // ------------------------------------------------------------------ 交互形态

    /** 支持多语自动检测的模型走自动模式，只能锁单语的模型走双按钮 */
    fun interactionFor(kind: ModelKind): BilingualInteraction = when (kind) {
        ModelKind.QWEN, ModelKind.WHISPER, ModelKind.ZIPFORMER_STREAM, ModelKind.CLOUD -> BilingualInteraction.AUTO_DETECT
        ModelKind.COHERE, ModelKind.CANARY -> BilingualInteraction.DUAL_BUTTON
    }

    /**
     * 主界面底部是否应该显示 A / B 说话人切换按钮：
     *  - 仅在开启双语对话、且当前模型支持锁定语言并走双按钮模式、
     *    且模型能同时覆盖 A / B 两种语种时显示；
     *  - 不能锁语言的模型（Qwen / Zipformer / 云端）或 Whisper 自动检测一律隐藏，
     *    Canary 遇到不支持的语种（如中文）时也隐藏失效的 A/B 按钮，避免出现不可用的假按钮。
     */
    fun shouldShowDualButtons(kind: ModelKind, config: BilingualConfig): Boolean {
        if (!config.enabled) return false
        if (interactionFor(kind) != BilingualInteraction.DUAL_BUTTON) return false
        if (!LangPolicy.lockSupported(kind)) return false
        return isSideSupported(kind, config.langA) && isSideSupported(kind, config.langB)
    }

    private val ZIPFORMER_STREAM_LANGS: Set<String> = setOf("zh", "en")

    /**
     * 模型对当前双语对的越界提示：
     *  - Canary：四语限制（fr / en / es / de）；
     *  - Zipformer 流式：专注中 / 英超低延迟，含其他语种（如法语）时提醒切换 Qwen3-ASR 或 Cohere。
     * 返回 null 表示该模型能覆盖这对语言。
     */
    fun modelWarning(kind: ModelKind, config: BilingualConfig): String? {
        val a = langOr(config.langA, "zh")
        val b = langOr(config.langB, "fr")
        return when (kind) {
            ModelKind.CANARY -> {
                val bad = listOf("A" to a, "B" to b).filter { it.second !in LangPolicy.CANARY_LANGS }
                if (bad.isEmpty()) return null
                val names = bad.joinToString("、") { (side, code) -> "${langLabel(code)}（$side 侧）" }
                "Canary 只支持 法语 fr / 英语 en / 西语 es / 德语 de；" +
                    "当前双语对 A=$a ↔ B=$b 中的 $names 不在支持范围。" +
                    "请把模型切到 Qwen3-ASR（自动识别语种）或 Cohere（多语可锁），或把双语对改成 Canary 支持的语言。"
            }
            ModelKind.ZIPFORMER_STREAM -> {
                val bad = listOf("A" to a, "B" to b).filter { it.second !in ZIPFORMER_STREAM_LANGS }
                if (bad.isEmpty()) return null
                val names = bad.joinToString("、") { (side, code) -> "${langLabel(code)}（$side 侧）" }
                "Zipformer 流式档专注 中文 zh / 英语 en 超低延迟（约 0.2s），" +
                    "当前双语对 A=$a ↔ B=$b 中的 $names 不在支持范围；法语等语种请切到 Qwen3-ASR 或 Cohere。"
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------ 引擎语言决策

    /**
     * 该模型能否在加载 / per-stream 切换时使用 [lang]。
     * - Canary：只有 [LangPolicy.CANARY_LANGS]（fr / en / es / de）；
     * - Cohere：只有 [LangPolicy.COHERE_LANGS]（14 语）；
     * - Zipformer 流式：只有中文 / 英语（`zh` / `en`）；
     * - Qwen3 / Whisper：接受任何语言码（语言对它们只是提示或自动检测）。
     */
    fun isSideSupported(kind: ModelKind, lang: String): Boolean = when (kind) {
        ModelKind.CANARY -> langOr(lang, "") in LangPolicy.CANARY_LANGS
        ModelKind.COHERE -> langOr(lang, "") in LangPolicy.COHERE_LANGS
        ModelKind.ZIPFORMER_STREAM -> langOr(lang, "") in ZIPFORMER_STREAM_LANGS
        ModelKind.QWEN, ModelKind.WHISPER, ModelKind.CLOUD -> true
    }

    /**
     * 统一计算「引擎加载 / 切语种」应该使用的语言码，避免 UI 各写一套分支。
     *
     * - 非双语：完全走 [LangPolicy.effective]（Cohere 恒锁、Whisper 看开关、Canary 四语回落、Qwen 恒空）；
     * - 双语 [BilingualInteraction.AUTO_DETECT]（Qwen / Whisper）：`""`，交给模型自动检测；
     * - 双语 [BilingualInteraction.DUAL_BUTTON]（Cohere / Canary）：当前侧语言；
     *   若该侧超出模型能力（如 Canary 的 zh），回落到对侧支持的语言，都不支持则 `"fr"`。
     */
    fun effectiveEngineLanguage(
        kind: ModelKind,
        bilingualMode: Boolean,
        activeSide: SpeakerSide,
        config: BilingualConfig,
        singleLang: String,
        singleLock: Boolean
    ): String {
        if (!bilingualMode) return LangPolicy.effective(kind, singleLock, singleLang).language
        if (interactionFor(kind) == BilingualInteraction.AUTO_DETECT) return ""

        val a = langOr(config.langA, "zh")
        val b = langOr(config.langB, "fr")
        val wanted = if (activeSide == SpeakerSide.A) a else b
        if (isSideSupported(kind, wanted)) return wanted
        val other = if (activeSide == SpeakerSide.A) b else a
        if (isSideSupported(kind, other)) return other
        return "fr"
    }

    // ------------------------------------------------------------------ 语种串归一化

    /**
     * 把 sherpa-onnx / 各家模型吐出来的语种串归一化成 ISO 639-1 小写码：
     * `"<|fr|>"` / `"fr-FR"` / `"fr_FR"` / `"French"` / `"zh-CN"` / `"Chinese"` / `"ENG"` → `"fr"` / `"zh"` / `"en"`。
     * 认不出来（`""` / `"auto"` / 乱码）返回 `""`，由调用方决定回落。
     */
    fun normalizeLangCode(raw: String?): String {
        val s = raw?.trim()?.lowercase(Locale.ROOT) ?: return ""
        if (s.isEmpty()) return ""
        val runs = ALPHA_RUN.findAll(s).map { it.value }.toList()
        if (runs.isEmpty()) return ""
        // 先认标准码（含 sherpa 的 <|fr|> 之类包裹，字母段直接就是码），再认语言全名
        for (r in runs) {
            if (r in LangPolicy.COHERE_LANGS) return r
            ALPHA3[r]?.let { return it }
        }
        for (r in runs) LANG_NAMES[r]?.let { return it }
        return ""
    }

    // ------------------------------------------------------------------ 单句语种判别

    /**
     * 在 [langA] / [langB] 之间判断 [text] 属于哪一侧。
     * 返回 `detectedLang to source`，source 只会是 `asr` / `script` / `lexical` / `fallback`。
     *
     * 优先级（真机校准后的顺序）：
     * 1. **跨文字体系时，文字体系是事实（Ground Truth）**：zh↔fr / zh↔en / ja↔en / ko↔fr / ar↔fr
     *    这类语对里，只要文本明确出现其中一种文字体系，就必须采信它，哪怕 ASR 报的 [asrLang]
     *    是另一侧。Qwen3-ASR / Whisper 的 `res.lang` 经常滞后或不准（纯中文被报成 `fr`），
     *    无条件让 asrLang 优先会把中文错判成法语，再反向翻译，导致「永远只译出一种语言」。
     * 2. 同属拉丁语系（fr↔en / fr↔de / fr↔es）或文本只有数字/标点时，[pickByScript] 给不出结论，
     *    此时优先采信匹配 A 或 B 的 [asrLang]。
     * 3. 再走拉丁词法（变音符号 + 停用词）。
     * 4. 最后回落 A。
     */
    fun detectBetween(
        text: String,
        langA: String,
        langB: String,
        asrLang: String = ""
    ): Pair<String, String> {
        val a = langOr(langA, "zh")
        val b = langOr(langB, "fr")

        pickByScript(text, a, b)?.let { return it to SOURCE_SCRIPT }

        val asr = normalizeLangCode(asrLang)
        if (asr.isNotEmpty() && (asr == a || asr == b)) return asr to SOURCE_ASR

        pickByLexical(text, a, b)?.let { return it to SOURCE_LEXICAL }
        return a to SOURCE_FALLBACK
    }

    // ------------------------------------------------------------------ 路由 + 引擎兼容

    /**
     * 双语路由：给出这句该归哪一侧、译到哪种语言、当前引擎能不能译。
     *
     * @param manualSide 双按钮模式下用户按下的按钮；非 null 时直接采信按钮（source = `manual`）
     * @param asrLang    ASR 自带的语种（Qwen / Whisper 可用）。跨文字体系时以文字体系为准；
     *                   同属拉丁语系（或文本无字母）时才优先采信它，见 [detectBetween]
     */
    fun route(
        text: String,
        config: BilingualConfig,
        translateEngine: String,
        asrLang: String = "",
        manualSide: SpeakerSide? = null
    ): RouteDecision {
        val a = langOr(config.langA, "zh")
        val b = langOr(config.langB, "fr")

        val side: SpeakerSide
        val detected: String
        val source: String
        if (manualSide != null) {
            side = manualSide
            detected = if (manualSide == SpeakerSide.A) a else b
            source = SOURCE_MANUAL
        } else {
            val (d, s) = detectBetween(text, a, b, asrLang)
            detected = d
            source = s
            side = if (b != a && d == b) SpeakerSide.B else SpeakerSide.A
        }
        val target = if (side == SpeakerSide.A) b else a
        val engine = checkEngineCompatibility(detected, target, translateEngine)
        return RouteDecision(
            side = side,
            detectedLang = detected,
            targetLang = target,
            detectionSource = source,
            translationSupported = engine.supported,
            warning = engine.warning,
            suggestedEngine = engine.suggestedEngine
        )
    }

    /**
     * 引擎方向兼容性：只有本地 OPUS-MT 是单向的（fr→zh），
     * 其余（NLLB 与全部云端引擎）任意 A↔B 都放行。
     */
    fun checkEngineCompatibility(
        detectedLang: String,
        targetLang: String,
        translateEngine: String
    ): EngineSupport {
        val engine = FreeTranslateParse.normalize(translateEngine)
        if (engine != FreeTranslateParse.LOCAL_OPUS) return EngineSupport(true)
        val src = langOr(detectedLang, "")
        val dst = langOr(targetLang, "")
        if (src == "fr" && dst == "zh") return EngineSupport(true)
        return EngineSupport(
            supported = false,
            warning = OPUS_WARNING,
            suggestedEngine = FreeTranslateParse.LOCAL_NLLB
        )
    }

    // ------------------------------------------------------------------ 内部实现

    /** 清洗失败时保留原值（可能是个还没进 LangPolicy 的新语种），只有空白才用默认 */
    private fun langOr(raw: String?, def: String): String {
        val n = normalizeLangCode(raw)
        if (n.isNotEmpty()) return n
        val t = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (t.isEmpty()) def else t
    }

    private fun langLabel(code: String): String {
        if (code.isBlank()) return "未指定语种"
        val label = LangPolicy.label(code)
        return if (label == code) code else label
    }

    private enum class ScriptFamily { HAN, KANA, HANGUL, ARABIC, GREEK, LATIN, OTHER }

    private fun familyOf(lang: String): ScriptFamily = when (lang) {
        "zh" -> ScriptFamily.HAN
        "ja" -> ScriptFamily.KANA
        "ko" -> ScriptFamily.HANGUL
        "ar" -> ScriptFamily.ARABIC
        "el" -> ScriptFamily.GREEK
        "fr", "en", "de", "es", "it", "pt", "nl", "pl", "vi" -> ScriptFamily.LATIN
        else -> ScriptFamily.OTHER
    }

    private class ScriptCounts(
        var han: Int = 0,
        var kana: Int = 0,
        var hangul: Int = 0,
        var arabic: Int = 0,
        var greek: Int = 0,
        var latin: Int = 0
    ) {
        val total: Int get() = han + kana + hangul + arabic + greek + latin
    }

    private fun countScripts(text: String): ScriptCounts {
        val c = ScriptCounts()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> c.han++
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> c.kana++
                Character.UnicodeScript.HANGUL -> c.hangul++
                Character.UnicodeScript.ARABIC -> c.arabic++
                Character.UnicodeScript.GREEK -> c.greek++
                Character.UnicodeScript.LATIN -> c.latin++
                else -> Unit
            }
        }
        return c
    }

    /**
     * 不同文字体系之间的判别：非拉丁文字每个字符携带的信息量更大，加权高于拉丁字母，
     * 这样「我用 iPhone 录音」这类中英混排仍能判成中文。
     */
    private fun scoreFor(family: ScriptFamily, c: ScriptCounts): Int = when (family) {
        ScriptFamily.HAN -> c.han * 3
        ScriptFamily.KANA -> c.kana * 4 + c.han * 3
        ScriptFamily.HANGUL -> c.hangul * 3
        ScriptFamily.ARABIC -> c.arabic * 3
        ScriptFamily.GREEK -> c.greek * 3
        ScriptFamily.LATIN -> c.latin
        ScriptFamily.OTHER -> 0
    }

    private fun pickByScript(text: String, a: String, b: String): String? {
        val fa = familyOf(a)
        val fb = familyOf(b)
        if (fa == ScriptFamily.OTHER || fb == ScriptFamily.OTHER) return null
        // 同一文字体系（fr↔en、fr↔de）交给词法打分
        if (fa == fb) return null
        val c = countScripts(text)
        if (c.total == 0) return null
        val sa = scoreFor(fa, c)
        val sb = scoreFor(fb, c)
        if (sa == 0 && sb == 0) return null
        if (sa != sb) return if (sa > sb) a else b
        // 平手：只有汉字没有假名时更像中文；其余平手不猜
        return when {
            fa == ScriptFamily.HAN && fb == ScriptFamily.KANA -> a
            fb == ScriptFamily.HAN && fa == ScriptFamily.KANA -> b
            else -> null
        }
    }

    private fun pickByLexical(text: String, a: String, b: String): String? {
        if (familyOf(a) != ScriptFamily.LATIN || familyOf(b) != ScriptFamily.LATIN) return null
        val low = text.lowercase(Locale.ROOT)
        if (low.isBlank()) return null
        val tokens = TOKEN.findAll(low).map { it.value }.toList()
        val sa = lexicalScore(low, tokens, a)
        val sb = lexicalScore(low, tokens, b)
        if (sa == sb) return null
        return if (sa > sb) a else b
    }

    /** 特色变音符权重高（几乎一票定性），高频停用词每条 +2 */
    private fun lexicalScore(low: String, tokens: List<String>, lang: String): Int {
        var score = 0
        val marks = MARKS[lang].orEmpty()
        if (marks.isNotEmpty()) for (ch in low) if (marks.indexOf(ch) >= 0) score += 3
        val stops = STOPWORDS[lang] ?: return score
        for (t in tokens) if (t in stops) score += 2
        return score
    }

    private val ALPHA_RUN = Regex("[\\p{L}]+")

    /** ISO 639-2/3 三字母码（sherpa 少数模型会吐三字母） */
    private val ALPHA3: Map<String, String> = mapOf(
        "fra" to "fr", "fre" to "fr",
        "eng" to "en",
        "zho" to "zh", "chi" to "zh",
        "deu" to "de", "ger" to "de",
        "spa" to "es",
        "ita" to "it",
        "por" to "pt",
        "nld" to "nl", "dut" to "nl",
        "pol" to "pl",
        "ell" to "el", "gre" to "el",
        "jpn" to "ja",
        "kor" to "ko",
        "vie" to "vi",
        "ara" to "ar"
    )

    /** 语言全名（Whisper 有时给 "French" / "Chinese"） */
    private val LANG_NAMES: Map<String, String> = mapOf(
        "french" to "fr", "francais" to "fr", "français" to "fr",
        "english" to "en",
        "chinese" to "zh", "mandarin" to "zh", "中文" to "zh",
        "german" to "de", "deutsch" to "de",
        "spanish" to "es", "espanol" to "es", "español" to "es",
        "italian" to "it", "italiano" to "it",
        "portuguese" to "pt", "portugues" to "pt",
        "dutch" to "nl",
        "polish" to "pl",
        "greek" to "el",
        "japanese" to "ja",
        "korean" to "ko",
        "vietnamese" to "vi",
        "arabic" to "ar",
        "auto" to "", "automatic" to "", "unknown" to "", "none" to ""
    )

    private val TOKEN = Regex("[\\p{L}']+")

    /** 特色变音符 / 特殊标点，彼此尽量不重叠 */
    private val MARKS: Map<String, String> = mapOf(
        "fr" to "éèêëçàâùûôîïœÿ",
        "de" to "äöüß",
        "es" to "ñ¿¡",
        "it" to "ìò",
        "pt" to "ãõ",
        "pl" to "ąćęłńśźż",
        "vi" to "ăđơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ",
        "nl" to ""
    )

    /** 高频停用词：刻意剔除了跨语言同形词（on / a / or / but / me / an / will 等） */
    private val STOPWORDS: Map<String, Set<String>> = mapOf(
        "fr" to setOf(
            "le", "la", "les", "un", "une", "des", "du", "de", "et", "est", "que", "qui",
            "pour", "dans", "avec", "sur", "pas", "je", "tu", "il", "elle", "nous", "vous",
            "ils", "elles", "ce", "cette", "ces", "mais", "au", "aux", "se", "ne", "sa",
            "mon", "ma", "mes", "notre", "votre", "être", "avoir", "fait", "faire", "très",
            "tout", "tous", "bien", "oui", "non", "bonjour", "bonsoir", "merci", "salut",
            "aujourd'hui", "pourquoi", "quand", "où", "aussi", "donc", "comme", "sans",
            "sous", "entre", "encore", "déjà", "toujours", "jamais", "beaucoup", "avez",
            "voudrais", "peux", "peut", "suis", "êtes", "sont", "était", "c'est", "j'ai",
            "s'il", "plaît", "voilà", "d'accord", "chez", "vers", "pendant", "après", "avant"
        ),
        "en" to setOf(
            "the", "and", "of", "to", "in", "at", "for", "with", "is", "are", "was", "were",
            "be", "been", "being", "am", "i", "you", "he", "she", "it", "we", "they", "him",
            "her", "us", "them", "my", "your", "his", "its", "our", "their", "this", "that",
            "these", "those", "do", "does", "did", "have", "has", "had", "not", "no", "yes",
            "so", "if", "what", "when", "where", "why", "how", "who", "from", "by", "about",
            "like", "please", "hello", "hi", "thanks", "thank", "good", "morning", "evening",
            "sorry", "want", "would", "can", "could", "should", "just", "very", "more",
            "some", "any", "there", "here", "all", "know", "think", "going", "get", "got"
        ),
        "de" to setOf(
            "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem",
            "einer", "und", "oder", "aber", "ist", "sind", "war", "waren", "bin", "bist",
            "ich", "du", "er", "sie", "es", "wir", "ihr", "nicht", "kein", "keine", "mit",
            "für", "von", "zu", "zum", "zur", "auf", "im", "am", "bei", "nach", "vor",
            "über", "unter", "aus", "dass", "weil", "wenn", "wie", "was", "wer", "wo",
            "warum", "auch", "noch", "schon", "sehr", "mehr", "ja", "nein", "bitte", "danke",
            "guten", "morgen", "tag", "hallo", "tschüss", "möchte", "möchten", "haben", "hat",
            "habe", "kann", "können", "muss", "werden", "wird", "diese", "dieser", "dieses",
            "mein", "meine", "dein", "deine", "unser", "unsere", "gern", "gerne", "doch",
            "mal", "nur", "etwas"
        ),
        "es" to setOf(
            "el", "la", "los", "las", "un", "una", "unos", "unas", "de", "del", "y", "o",
            "pero", "es", "son", "era", "fue", "ser", "estar", "está", "estoy", "estamos",
            "que", "qué", "como", "cómo", "por", "para", "con", "sin", "en", "al", "se",
            "su", "sus", "mi", "mis", "tu", "tus", "nuestro", "yo", "tú", "él", "ella",
            "nosotros", "ellos", "ellas", "usted", "ustedes", "no", "sí", "muy", "más",
            "también", "porque", "cuando", "donde", "dónde", "hay", "tiene", "tengo",
            "quiero", "hola", "buenos", "días", "gracias", "favor", "adiós", "bien",
            "mal", "todo", "nada", "ya", "aquí", "allí"
        ),
        "it" to setOf(
            "il", "lo", "la", "i", "gli", "le", "un", "una", "uno", "di", "del", "della",
            "e", "è", "sono", "che", "chi", "per", "con", "senza", "su", "non", "io", "tu",
            "lui", "lei", "noi", "voi", "loro", "questo", "questa", "questi", "molto",
            "anche", "perché", "quando", "dove", "come", "ciao", "buongiorno", "grazie",
            "prego", "sì", "bene", "male", "tutto", "niente", "già", "qui", "ci"
        ),
        "pt" to setOf(
            "o", "a", "os", "as", "um", "uma", "de", "do", "da", "dos", "das", "e", "ou",
            "mas", "é", "são", "era", "foi", "ser", "estar", "está", "que", "como", "por",
            "para", "com", "sem", "em", "no", "na", "se", "seu", "sua", "meu", "minha",
            "eu", "tu", "ele", "ela", "nós", "eles", "elas", "você", "não", "sim", "muito",
            "mais", "também", "porque", "quando", "onde", "olá", "bom", "dia", "obrigado",
            "obrigada", "tudo", "nada", "já", "aqui", "ali", "tem", "tenho", "quero"
        ),
        "nl" to setOf(
            "de", "het", "een", "en", "of", "maar", "is", "zijn", "was", "waren", "ik",
            "jij", "hij", "zij", "wij", "jullie", "niet", "geen", "met", "voor", "van",
            "op", "in", "bij", "naar", "uit", "dat", "dit", "deze", "die", "wat", "wie",
            "waar", "waarom", "hoe", "ook", "nog", "al", "heel", "ja", "nee", "alsjeblieft",
            "dank", "goed", "hallo", "goedemorgen", "wil", "kan", "moet", "hebben", "heeft"
        ),
        "pl" to setOf(
            "i", "w", "na", "z", "do", "nie", "się", "jest", "są", "był", "była", "było",
            "to", "ten", "ta", "te", "ja", "ty", "on", "ona", "my", "wy", "oni", "ale",
            "lub", "że", "jak", "co", "kto", "gdzie", "kiedy", "dlaczego", "dla", "przez",
            "bez", "pod", "nad", "tak", "nie", "bardzo", "jeszcze", "już", "cześć",
            "dzień", "dobry", "dziękuję", "proszę", "chcę", "mogę", "mieć", "ma"
        ),
        "vi" to setOf(
            "và", "của", "là", "không", "tôi", "bạn", "có", "được", "những", "các", "một",
            "cho", "với", "trong", "này", "đó", "thì", "mà", "như", "rất", "cũng", "đã",
            "sẽ", "đang", "ở", "ra", "vào", "lên", "xuống", "chào", "cảm", "ơn", "xin",
            "vâng", "ừ", "tốt", "đúng", "sai", "nhiều", "ít", "gì", "ai", "đâu", "sao"
        )
    )
}

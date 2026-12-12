package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双语双向对话的纯逻辑回归位：
 *  - 4 个模型各自该走哪种交互形态（自动检测 / 双人按钮）；
 *  - Canary 四语越界必须给出能照做中文提示；
 *  - 语种串归一化要吃掉 sherpa 的 `<|fr|>`、`fr-FR`、`French` 这些脏格式；
 *  - 单句判别：不同文字体系走脚本，同为拉丁语系走变音符 + 停用词；
 *  - OPUS 单向（fr→zh）必须拦反向并推荐 NLLB，NLLB / 云端双向放行。
 */
class BilingualRouterTest {

    private val zhFr = BilingualConfig(enabled = true, langA = "zh", langB = "fr")
    private val frEn = BilingualConfig(enabled = true, langA = "fr", langB = "en")

    // ---------------------------------------------------------------- 交互形态

    @Test
    fun qwenAutoDetects() {
        assertEquals(BilingualInteraction.AUTO_DETECT, BilingualRouter.interactionFor(ModelKind.QWEN))
    }

    @Test
    fun whisperAutoDetects() {
        assertEquals(BilingualInteraction.AUTO_DETECT, BilingualRouter.interactionFor(ModelKind.WHISPER))
    }

    @Test
    fun cohereNeedsDualButtons() {
        assertEquals(BilingualInteraction.DUAL_BUTTON, BilingualRouter.interactionFor(ModelKind.COHERE))
    }

    @Test
    fun canaryNeedsDualButtons() {
        assertEquals(BilingualInteraction.DUAL_BUTTON, BilingualRouter.interactionFor(ModelKind.CANARY))
    }

    // ---------------------------------------------------------------- 模型越界提示

    @Test
    fun canaryWarnsOnDefaultZhFrPair() {
        val w = BilingualRouter.modelWarning(ModelKind.CANARY, zhFr)
        assertNotNull(w)
        val msg = w!!
        assertTrue(msg.contains("Canary"))
        assertTrue(msg.contains("中文"))
        assertTrue(msg.contains("Qwen3-ASR"))
        assertTrue(msg.contains("Cohere"))
    }

    @Test
    fun canarySilentOnSupportedPair() {
        assertNull(BilingualRouter.modelWarning(ModelKind.CANARY, BilingualConfig(true, "fr", "en")))
        assertNull(BilingualRouter.modelWarning(ModelKind.CANARY, BilingualConfig(true, "de", "es")))
    }

    @Test
    fun canaryWarnsWhenOnlyOneSideUnsupported() {
        val w = BilingualRouter.modelWarning(ModelKind.CANARY, BilingualConfig(true, "fr", "ja"))
        assertNotNull(w)
        val msg = w!!
        assertTrue(msg.contains("ja"))
        assertFalse(msg.contains("fr（A 侧）"))   // 法语这一侧是支持的，不该被点名
    }

    @Test
    fun zipformerStreamAutoDetectsAndWarnsWhenPairContainsFrench() {
        assertEquals(BilingualInteraction.AUTO_DETECT, BilingualRouter.interactionFor(ModelKind.ZIPFORMER_STREAM))

        assertNull(BilingualRouter.modelWarning(ModelKind.ZIPFORMER_STREAM, BilingualConfig(true, "zh", "en")))
        assertNull(BilingualRouter.modelWarning(ModelKind.ZIPFORMER_STREAM, BilingualConfig(true, "en", "zh")))

        val warn = BilingualRouter.modelWarning(ModelKind.ZIPFORMER_STREAM, zhFr)
        assertNotNull(warn)
        val msg = warn!!
        assertTrue(msg.contains("法语"))
        assertTrue(msg.contains("Qwen3-ASR"))
        assertTrue(msg.contains("Cohere"))

        assertTrue(BilingualRouter.isSideSupported(ModelKind.ZIPFORMER_STREAM, "zh"))
        assertTrue(BilingualRouter.isSideSupported(ModelKind.ZIPFORMER_STREAM, "en"))
        assertFalse(BilingualRouter.isSideSupported(ModelKind.ZIPFORMER_STREAM, "fr"))
        assertFalse(BilingualRouter.isSideSupported(ModelKind.ZIPFORMER_STREAM, ""))

        assertEquals(
            "",
            BilingualRouter.effectiveEngineLanguage(ModelKind.ZIPFORMER_STREAM, true, SpeakerSide.A, zhFr, "fr", true)
        )
        assertEquals(
            "",
            BilingualRouter.effectiveEngineLanguage(ModelKind.ZIPFORMER_STREAM, false, SpeakerSide.A, zhFr, "zh", true)
        )
    }

    @Test
    fun otherModelsNeverWarnOnLanguages() {
        for (kind in listOf(ModelKind.QWEN, ModelKind.WHISPER, ModelKind.COHERE)) {
            assertNull(BilingualRouter.modelWarning(kind, zhFr))
        }
    }

    // ---------------------------------------------------------------- 语种串归一化

    @Test
    fun normalizeStripsSherpaToken() {
        assertEquals("fr", BilingualRouter.normalizeLangCode("<|fr|>"))
        assertEquals("zh", BilingualRouter.normalizeLangCode("<|zh|>"))
        assertEquals("en", BilingualRouter.normalizeLangCode(" <|EN|> "))
    }

    @Test
    fun normalizeHandlesRegionSubtags() {
        assertEquals("fr", BilingualRouter.normalizeLangCode("fr-FR"))
        assertEquals("fr", BilingualRouter.normalizeLangCode("fr_FR"))
        assertEquals("zh", BilingualRouter.normalizeLangCode("zh-CN"))
        assertEquals("zh", BilingualRouter.normalizeLangCode("zh-Hans"))
        assertEquals("de", BilingualRouter.normalizeLangCode("de-DE"))
    }

    @Test
    fun normalizeHandlesLanguageNames() {
        assertEquals("fr", BilingualRouter.normalizeLangCode("French"))
        assertEquals("zh", BilingualRouter.normalizeLangCode("Chinese"))
        assertEquals("ja", BilingualRouter.normalizeLangCode("Japanese"))
        assertEquals("ar", BilingualRouter.normalizeLangCode("Arabic"))
    }

    @Test
    fun normalizeHandlesIso3AndBareCodes() {
        assertEquals("fr", BilingualRouter.normalizeLangCode("fra"))
        assertEquals("zh", BilingualRouter.normalizeLangCode("zho"))
        assertEquals("ja", BilingualRouter.normalizeLangCode("jpn"))
        assertEquals("en", BilingualRouter.normalizeLangCode("EN"))
        assertEquals("en", BilingualRouter.normalizeLangCode("en"))
    }

    @Test
    fun normalizeRejectsUnknownAndBlank() {
        assertEquals("", BilingualRouter.normalizeLangCode(null))
        assertEquals("", BilingualRouter.normalizeLangCode(""))
        assertEquals("", BilingualRouter.normalizeLangCode("   "))
        assertEquals("", BilingualRouter.normalizeLangCode("auto"))
        assertEquals("", BilingualRouter.normalizeLangCode("???"))
        assertEquals("", BilingualRouter.normalizeLangCode("xx"))
    }

    // ---------------------------------------------------------------- 脚本判别

    @Test
    fun chineseSentenceBeatsFrenchPair() {
        val (lang, src) = BilingualRouter.detectBetween("你好，我想订一杯咖啡。", "zh", "fr")
        assertEquals("zh", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun frenchSentenceBeatsChinesePair() {
        val (lang, src) = BilingualRouter.detectBetween("Bonjour, je voudrais un café.", "zh", "fr")
        assertEquals("fr", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun englishSentenceBeatsChinesePair() {
        val (lang, src) = BilingualRouter.detectBetween("Could you send me the report today?", "zh", "en")
        assertEquals("en", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun kanaMarksJapaneseAgainstEnglish() {
        val (lang, src) = BilingualRouter.detectBetween("こんにちは、元気ですか？", "ja", "en")
        assertEquals("ja", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun arabicScriptBeatsFrench() {
        val (lang, src) = BilingualRouter.detectBetween("مرحبا، كيف حالك اليوم؟", "ar", "fr")
        assertEquals("ar", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    // ---------------------------------------------------------------- 拉丁词法判别

    @Test
    fun frenchLexicalAgainstEnglish() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Je voudrais un café et un croissant, s'il vous plaît.", "fr", "en"
        )
        assertEquals("fr", lang)
        assertEquals(BilingualRouter.SOURCE_LEXICAL, src)
    }

    @Test
    fun englishLexicalAgainstFrench() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Could you send the report by Friday, please?", "fr", "en"
        )
        assertEquals("en", lang)
        assertEquals(BilingualRouter.SOURCE_LEXICAL, src)
    }

    @Test
    fun germanUmlautBeatsFrench() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Guten Morgen, ich möchte einen Kaffee bitte.", "fr", "de"
        )
        assertEquals("de", lang)
        assertEquals(BilingualRouter.SOURCE_LEXICAL, src)
    }

    @Test
    fun spanishMarksBeatFrench() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Hola, ¿dónde está la estación? Quiero un café, por favor.", "fr", "es"
        )
        assertEquals("es", lang)
        assertEquals(BilingualRouter.SOURCE_LEXICAL, src)
    }

    // ---------------------------------------------------------------- 跨文字体系：文字是事实

    @Test
    fun chineseTextWithWrongFrenchAsrLangStillWins() {
        // 真机 Qwen3 / Whisper 经常把纯中文报成 fr，此时必须相信文字体系
        val (lang, src) = BilingualRouter.detectBetween(
            "你好，请问洗手间在哪？", "zh", "fr", asrLang = "fr"
        )
        assertEquals("zh", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun frenchTextWithWrongChineseAsrLangStillWins() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Bonjour, où sont les toilettes ?", "zh", "fr", asrLang = "zh"
        )
        assertEquals("fr", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun chineseTextAgainstEnglishIgnoresEnglishAsrLang() {
        val (lang, src) = BilingualRouter.detectBetween(
            "请问最近的地铁站怎么走？", "zh", "en", asrLang = "en"
        )
        assertEquals("zh", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun japaneseTextAgainstEnglishIgnoresEnglishAsrLang() {
        val (lang, src) = BilingualRouter.detectBetween(
            "こんにちは、元気ですか？", "ja", "en", asrLang = "en"
        )
        assertEquals("ja", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun koreanTextAgainstFrenchIgnoresFrenchAsrLang() {
        val (lang, src) = BilingualRouter.detectBetween(
            "안녕하세요, 오늘 날씨가 좋네요.", "ko", "fr", asrLang = "fr"
        )
        assertEquals("ko", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun arabicTextAgainstFrenchIgnoresFrenchAsrLang() {
        val (lang, src) = BilingualRouter.detectBetween(
            "مرحبا، كيف حالك اليوم؟", "ar", "fr", asrLang = "fr"
        )
        assertEquals("ar", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    // ---------------------------------------------------------------- 同拉丁语系：ASR 优先

    @Test
    fun asrLanguageWinsWhenPairSharesLatinScript() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Bonjour tout le monde", "fr", "en", asrLang = "<|en|>"
        )
        assertEquals("en", lang)
        assertEquals(BilingualRouter.SOURCE_ASR, src)
    }

    @Test
    fun asrLanguageWinsOverLatinLexicalEvidence() {
        // 文本明显是法语，但同一文字体系下 ASR 的判断优先于词法（用于模型上下文纠偏）
        val (lang, src) = BilingualRouter.detectBetween(
            "Je voudrais un café et un croissant, s'il vous plaît.", "fr", "en", asrLang = "en"
        )
        assertEquals("en", lang)
        assertEquals(BilingualRouter.SOURCE_ASR, src)
    }

    @Test
    fun asrLanguageOutsidePairIsIgnored() {
        val (lang, src) = BilingualRouter.detectBetween(
            "Bonjour tout le monde", "zh", "fr", asrLang = "de"
        )
        assertEquals("fr", lang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, src)
    }

    @Test
    fun digitsOnlyFallsBackToLangA() {
        val (lang, src) = BilingualRouter.detectBetween("12345 ?!", "zh", "fr")
        assertEquals("zh", lang)
        assertEquals(BilingualRouter.SOURCE_FALLBACK, src)
    }

    @Test
    fun digitsOnlyDefersToMatchingAsrLanguage() {
        val (lang, src) = BilingualRouter.detectBetween("12345 ?!", "zh", "fr", asrLang = "fr")
        assertEquals("fr", lang)
        assertEquals(BilingualRouter.SOURCE_ASR, src)
    }

    // ---------------------------------------------------------------- 路由

    @Test
    fun manualSideAOverridesDetection() {
        val d = BilingualRouter.route(
            "Bonjour", zhFr, FreeTranslateParse.GEMINI, manualSide = SpeakerSide.A
        )
        assertEquals(SpeakerSide.A, d.side)
        assertEquals("zh", d.detectedLang)
        assertEquals("fr", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_MANUAL, d.detectionSource)
        assertTrue(d.translationSupported)
        assertNull(d.warning)
    }

    @Test
    fun manualSideBRoutesBackToLangA() {
        val d = BilingualRouter.route(
            "你好", zhFr, FreeTranslateParse.GEMINI, manualSide = SpeakerSide.B
        )
        assertEquals(SpeakerSide.B, d.side)
        assertEquals("fr", d.detectedLang)
        assertEquals("zh", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_MANUAL, d.detectionSource)
    }

    @Test
    fun autoDetectFrenchRoutesToChinese() {
        val d = BilingualRouter.route("Je voudrais un café, s'il vous plaît.", zhFr, FreeTranslateParse.GEMINI)
        assertEquals(SpeakerSide.B, d.side)
        assertEquals("fr", d.detectedLang)
        assertEquals("zh", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, d.detectionSource)
        assertTrue(d.translationSupported)
    }

    @Test
    fun asrLanguageDrivesRouteWithinSameScriptPair() {
        val d = BilingualRouter.route(
            "Bonjour", frEn, FreeTranslateParse.GEMINI, asrLang = "en"
        )
        assertEquals(SpeakerSide.B, d.side)
        assertEquals("en", d.detectedLang)
        assertEquals("fr", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_ASR, d.detectionSource)
    }

    @Test
    fun wronglyReportedFrenchAsrLangStillRoutesChineseToFrench() {
        val d = BilingualRouter.route(
            "你好，请问洗手间在哪？", zhFr, FreeTranslateParse.GEMINI, asrLang = "fr"
        )
        assertEquals(SpeakerSide.A, d.side)
        assertEquals("zh", d.detectedLang)
        assertEquals("fr", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, d.detectionSource)
    }

    @Test
    fun wronglyReportedChineseAsrLangStillRoutesFrenchToChinese() {
        val d = BilingualRouter.route(
            "Bonjour, je voudrais un café.", zhFr, FreeTranslateParse.GEMINI, asrLang = "zh"
        )
        assertEquals(SpeakerSide.B, d.side)
        assertEquals("fr", d.detectedLang)
        assertEquals("zh", d.targetLang)
        assertEquals(BilingualRouter.SOURCE_SCRIPT, d.detectionSource)
    }

    // ---------------------------------------------------------------- 引擎兼容性

    @Test
    fun opusAllowsFrenchToChinese() {
        val d = BilingualRouter.route("Bonjour, je voudrais un café.", zhFr, FreeTranslateParse.LOCAL_OPUS)
        assertEquals("fr", d.detectedLang)
        assertEquals("zh", d.targetLang)
        assertTrue(d.translationSupported)
        assertNull(d.warning)
        assertNull(d.suggestedEngine)
    }

    @Test
    fun opusBlocksChineseToFrenchAndSuggestsNllb() {
        val d = BilingualRouter.route("你好，我想订一杯咖啡。", zhFr, FreeTranslateParse.LOCAL_OPUS)
        assertEquals(SpeakerSide.A, d.side)
        assertEquals("zh", d.detectedLang)
        assertEquals("fr", d.targetLang)
        assertFalse(d.translationSupported)
        assertEquals("OPUS 仅支持法→中，请切 NLLB 或云端翻译", d.warning)
        assertEquals(FreeTranslateParse.LOCAL_NLLB, d.suggestedEngine)
    }

    @Test
    fun opusBlocksOtherDirectionsEvenInManualMode() {
        val enZh = BilingualConfig(true, "en", "zh")
        val d = BilingualRouter.route("Hello", enZh, FreeTranslateParse.LOCAL_OPUS, manualSide = SpeakerSide.A)
        assertEquals("en", d.detectedLang)
        assertEquals("zh", d.targetLang)
        assertFalse(d.translationSupported)
        assertNotNull(d.warning)
        assertEquals(FreeTranslateParse.LOCAL_NLLB, d.suggestedEngine)
    }

    @Test
    fun nllbSupportsBothDirections() {
        val zhToFr = BilingualRouter.route("你好", zhFr, FreeTranslateParse.LOCAL_NLLB)
        assertTrue(zhToFr.translationSupported)
        assertNull(zhToFr.warning)
        val frToZh = BilingualRouter.route("Bonjour", zhFr, FreeTranslateParse.LOCAL_NLLB)
        assertTrue(frToZh.translationSupported)
        assertNull(frToZh.warning)
    }

    @Test
    fun cloudEnginesSupportBothDirections() {
        for (engine in listOf(FreeTranslateParse.GEMINI, FreeTranslateParse.GOOGLE, FreeTranslateParse.MYMEMORY)) {
            val zhToFr = BilingualRouter.route("你好", zhFr, engine)
            assertTrue("$engine 应支持 zh→fr", zhToFr.translationSupported)
            assertNull(zhToFr.warning)
            val frToZh = BilingualRouter.route("Bonjour", zhFr, engine)
            assertTrue("$engine 应支持 fr→zh", frToZh.translationSupported)
            assertNull(frToZh.warning)
        }
    }

    @Test
    fun unknownEngineIdFallsBackToCloudAndPasses() {
        val d = BilingualRouter.route("你好", zhFr, "no-such-engine")
        assertTrue(d.translationSupported)
        assertNull(d.suggestedEngine)
    }

    @Test
    fun engineCompatibilityIsExposedDirectly() {
        assertTrue(BilingualRouter.checkEngineCompatibility("fr", "zh", FreeTranslateParse.LOCAL_OPUS).supported)
        val blocked = BilingualRouter.checkEngineCompatibility("zh", "fr", FreeTranslateParse.LOCAL_OPUS)
        assertFalse(blocked.supported)
        assertEquals(BilingualRouter.OPUS_WARNING, blocked.warning)
        assertEquals(FreeTranslateParse.LOCAL_NLLB, blocked.suggestedEngine)
        assertTrue(BilingualRouter.checkEngineCompatibility("en", "ja", FreeTranslateParse.GOOGLE).supported)
    }

    // ---------------------------------------------------------------- 模型语种能力

    @Test
    fun canarySupportsOnlyFourLanguages() {
        for (code in LangPolicy.CANARY_LANGS) {
            assertTrue("Canary 应支持 $code", BilingualRouter.isSideSupported(ModelKind.CANARY, code))
        }
        for (code in listOf("zh", "ja", "ko", "it", "pt", "vi", "ar")) {
            assertFalse("Canary 不该支持 $code", BilingualRouter.isSideSupported(ModelKind.CANARY, code))
        }
        assertFalse(BilingualRouter.isSideSupported(ModelKind.CANARY, ""))
    }

    @Test
    fun cohereSupportsAllFourteenLanguages() {
        for (code in LangPolicy.COHERE_LANGS) {
            assertTrue("Cohere 应支持 $code", BilingualRouter.isSideSupported(ModelKind.COHERE, code))
        }
        assertFalse(BilingualRouter.isSideSupported(ModelKind.COHERE, "xx"))
        assertFalse(BilingualRouter.isSideSupported(ModelKind.COHERE, ""))
    }

    @Test
    fun qwenAndWhisperAcceptAnyLanguage() {
        for (kind in listOf(ModelKind.QWEN, ModelKind.WHISPER)) {
            for (code in listOf("zh", "fr", "en", "ja", "ar", "xx")) {
                assertTrue("$kind 应接受 $code", BilingualRouter.isSideSupported(kind, code))
            }
        }
    }

    // ---------------------------------------------------------------- 引擎语言决策

    @Test
    fun bilingualAutoDetectAlwaysUsesEmptyLanguage() {
        for (kind in listOf(ModelKind.QWEN, ModelKind.WHISPER)) {
            for (side in SpeakerSide.values()) {
                assertEquals(
                    "",
                    BilingualRouter.effectiveEngineLanguage(kind, true, side, zhFr, "fr", true)
                )
                assertEquals(
                    "",
                    BilingualRouter.effectiveEngineLanguage(kind, true, side, frEn, "zh", false)
                )
            }
        }
    }

    @Test
    fun bilingualDualButtonFollowsActiveSide() {
        assertEquals("zh", BilingualRouter.effectiveEngineLanguage(ModelKind.COHERE, true, SpeakerSide.A, zhFr, "fr", false))
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.COHERE, true, SpeakerSide.B, zhFr, "fr", false))
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.COHERE, true, SpeakerSide.A, frEn, "zh", false))
        assertEquals("en", BilingualRouter.effectiveEngineLanguage(ModelKind.COHERE, true, SpeakerSide.B, frEn, "zh", false))
    }

    @Test
    fun bilingualDualButtonFallsBackWhenSideIsUnsupported() {
        // Canary + zh↔fr：zh 侧不支持，A 回落到对侧支持的 fr
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.A, zhFr, "fr", false))
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.B, zhFr, "fr", false))
        // Canary + fr↔en：两侧都支持，各归各的
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.A, frEn, "zh", false))
        assertEquals("en", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.B, frEn, "zh", false))
        // Canary + ja↔ko：两侧都不支持，回落 fr
        val jaKo = BilingualConfig(true, "ja", "ko")
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.A, jaKo, "fr", false))
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, true, SpeakerSide.B, jaKo, "fr", false))
    }

    @Test
    fun nonBilingualModeDelegatesToLangPolicy() {
        // Cohere：恒锁
        assertEquals("en", BilingualRouter.effectiveEngineLanguage(ModelKind.COHERE, false, SpeakerSide.A, zhFr, "en", false))
        // Whisper：关锁 = 自动检测（""），开锁 = 所选语言
        assertEquals("", BilingualRouter.effectiveEngineLanguage(ModelKind.WHISPER, false, SpeakerSide.A, zhFr, "en", false))
        assertEquals("en", BilingualRouter.effectiveEngineLanguage(ModelKind.WHISPER, false, SpeakerSide.A, zhFr, "en", true))
        // Canary：不支持的语言回落 fr
        assertEquals("fr", BilingualRouter.effectiveEngineLanguage(ModelKind.CANARY, false, SpeakerSide.A, zhFr, "ja", true))
        // Qwen：恒自动
        assertEquals("", BilingualRouter.effectiveEngineLanguage(ModelKind.QWEN, false, SpeakerSide.A, zhFr, "fr", true))
        // Cloud：恒自动
        assertEquals("", BilingualRouter.effectiveEngineLanguage(ModelKind.CLOUD, false, SpeakerSide.A, zhFr, "fr", true))
    }

    @Test
    fun dualButtonsHiddenWhenModelCannotLockOrPairUnsupported() {
        // Cohere 锁定 14 语：双语开启时显示 A/B
        assertTrue(BilingualRouter.shouldShowDualButtons(ModelKind.COHERE, zhFr))
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.COHERE, zhFr.copy(enabled = false)))

        // 不能锁语言的模型（Qwen / Zipformer / Cloud）与 Whisper 自动检测：必须隐藏 A/B
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.QWEN, zhFr))
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.WHISPER, zhFr))
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.ZIPFORMER_STREAM, zhFr))
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.CLOUD, zhFr))

        // Canary：法↔英两侧都支持时显示 A/B；中↔法（不支持中文）时隐藏失效 A/B 按钮
        assertTrue(BilingualRouter.shouldShowDualButtons(ModelKind.CANARY, frEn))
        assertFalse(BilingualRouter.shouldShowDualButtons(ModelKind.CANARY, zhFr))
    }
}

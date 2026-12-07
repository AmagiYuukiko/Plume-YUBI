package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首次启动三步引导的纯逻辑单测（不需要设备、不依赖 Android）。
 *
 * 重点守三条：① 什么时候该弹；② 从哪一步开始、角标序号对不对；
 * ③ 预设写进设置后模型/语言/双语字段必须自洽，且指向真实存在的模型。
 */
class OnboardingFlowTest {

    // ───── shouldShowOnLaunch ─────

    @Test
    fun showsOnFirstLaunchWithoutAnyModel() {
        assertTrue(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = false,
                installedModelCount = 0,
                isAutotest = false
            )
        )
    }

    @Test
    fun hidesOnceOnboardingCompleted() {
        assertFalse(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = true,
                installedModelCount = 0,
                isAutotest = false
            )
        )
        assertFalse(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = true,
                installedModelCount = 3,
                isAutotest = false
            )
        )
    }

    @Test
    fun hidesWhenAnyModelIsAlreadyInstalled() {
        // 老用户升级上来时手机上已有模型，不该被引导打断
        assertFalse(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = false,
                installedModelCount = 1,
                isAutotest = false
            )
        )
        assertFalse(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = false,
                installedModelCount = ModelSpecs.all.size,
                isAutotest = false
            )
        )
    }

    @Test
    fun autotestNeverShowsEvenOnFirstLaunch() {
        assertFalse(
            OnboardingFlow.shouldShowOnLaunch(
                onboardingCompleted = false,
                installedModelCount = 0,
                isAutotest = true
            )
        )
        // 设备端跑分靠 intent/flag 触发，引导挡在前面会让脚本一上来就点不到麦克风
        for (completed in booleanArrayOf(false, true)) {
            for (count in intArrayOf(0, 1, ModelSpecs.all.size)) {
                assertFalse(
                    "completed=$completed count=$count",
                    OnboardingFlow.shouldShowOnLaunch(completed, count, isAutotest = true)
                )
            }
        }
    }

    @Test
    fun shouldShowMatchesFlagTruthTable() {
        for (completed in booleanArrayOf(false, true)) {
            for (count in intArrayOf(0, 1, 4)) {
                for (autotest in booleanArrayOf(false, true)) {
                    val expected = !autotest && !completed && count == 0
                    assertEquals(
                        "completed=$completed count=$count autotest=$autotest",
                        expected,
                        OnboardingFlow.shouldShowOnLaunch(completed, count, autotest)
                    )
                }
            }
        }
    }

    // ───── initialStep / stepNumber ─────

    @Test
    fun initialStepSkipsDownloadWhenModelIsReady() {
        assertEquals(OnboardingStep.DOWNLOAD_MODEL, OnboardingFlow.initialStep(hasReadyModel = false))
        assertEquals(OnboardingStep.TRY_SAMPLE, OnboardingFlow.initialStep(hasReadyModel = true))
    }

    @Test
    fun stepNumbersRunOneToThree() {
        assertEquals(1, OnboardingFlow.stepNumber(OnboardingStep.DOWNLOAD_MODEL))
        assertEquals(2, OnboardingFlow.stepNumber(OnboardingStep.TRY_SAMPLE))
        assertEquals(3, OnboardingFlow.stepNumber(OnboardingStep.START_SPEAKING))
        assertEquals(OnboardingStep.values().size, OnboardingFlow.TOTAL_STEPS)
        // 序必须严格递增，否则「2 / 3」的角标会错位
        val numbers = OnboardingStep.values().map { OnboardingFlow.stepNumber(it) }
        assertEquals(listOf(1, 2, 3), numbers)
    }

    // ───── applyPreset ─────

    @Test
    fun lightweightPresetLocksFrenchCanary() {
        val base = AsrSettings() // 默认 Cohere + 双语关
        val s = OnboardingFlow.applyPreset(base, OnboardingPreset.LIGHTWEIGHT_FR)

        assertEquals(ModelSpecs.CANARY.id, s.modelId)
        assertEquals("canary-180m", s.modelId)
        assertEquals("fr", s.language)
        assertTrue("Canary 是构建期语言参数，必须锁语言", s.languageLock)
        assertFalse(s.bilingualMode)
        assertEquals(ModelKind.CANARY, s.kind)
        // 预设只动模型/语言/双语，不顺手改线程、VAD、翻译等其它字段
        assertEquals(base.threads, s.threads)
        assertEquals(base.vadThreshold, s.vadThreshold, 0.0001f)
        assertEquals(base.autoTranslate, s.autoTranslate)
        assertEquals(base.translateEngine, s.translateEngine)
        assertEquals(base.targetLang, s.targetLang)
    }

    @Test
    fun lightweightPresetTurnsBilingualOff() {
        val bilingualOn = AsrSettings(
            modelId = ModelSpecs.QWEN.id,
            bilingualMode = true,
            bilingualLangA = "zh",
            bilingualLangB = "fr"
        )
        val s = OnboardingFlow.applyPreset(bilingualOn, OnboardingPreset.LIGHTWEIGHT_FR)
        assertFalse(s.bilingualMode)
        assertEquals(ModelSpecs.CANARY.id, s.modelId)
    }

    @Test
    fun bilingualPresetSelectsQwenZhFr() {
        val s = OnboardingFlow.applyPreset(AsrSettings(), OnboardingPreset.BILINGUAL_ZH_FR)

        assertEquals(ModelSpecs.QWEN.id, s.modelId)
        assertEquals("qwen3-asr", s.modelId)
        assertTrue(s.bilingualMode)
        assertEquals("zh", s.bilingualLangA)
        assertEquals("fr", s.bilingualLangB)
        assertEquals(ModelKind.QWEN, s.kind)
        // Qwen 不支持锁语言，预设不该把它当成 Cohere 用
        assertFalse(ModelSpecs.QWEN.lockedLanguages)
        assertEquals("zh", s.bilingualConfig.langA)
        assertEquals("fr", s.bilingualConfig.langB)
        assertTrue(s.bilingualConfig.enabled)
    }

    @Test
    fun presetsCanBeSwitchedBackAndForth() {
        var s = OnboardingFlow.applyPreset(AsrSettings(), OnboardingPreset.BILINGUAL_ZH_FR)
        s = OnboardingFlow.applyPreset(s, OnboardingPreset.LIGHTWEIGHT_FR)
        assertEquals(ModelSpecs.CANARY.id, s.modelId)
        assertFalse(s.bilingualMode)
        assertTrue(s.languageLock)

        s = OnboardingFlow.applyPreset(s, OnboardingPreset.BILINGUAL_ZH_FR)
        assertEquals(ModelSpecs.QWEN.id, s.modelId)
        assertTrue(s.bilingualMode)
        assertEquals("zh", s.bilingualLangA)
        assertEquals("fr", s.bilingualLangB)
    }

    @Test
    fun applyPresetRepairsIllegalFields() {
        // 脏设置（越界线程 / 非法语言 / 非法模型）经预设 + sanitized() 后必须合法
        val dirty = AsrSettings(modelId = "not-a-model", threads = 5, language = "xx", bilingualLangA = "xx", bilingualLangB = "xx")
        for (preset in OnboardingPreset.values()) {
            val s = OnboardingFlow.applyPreset(dirty, preset)
            assertEquals(preset.modelId, s.modelId)
            assertNotNull(s.model)
            assertTrue(s.threads in listOf(1, 2, 4, 6, 8))
            assertTrue(s.language in LangPolicy.COHERE_LANGS)
            assertFalse("双语两侧不能撞成同一种语言", s.bilingualLangA == s.bilingualLangB)
        }
    }

    // ───── 预设目录本身 ─────

    @Test
    fun everyPresetPointsAtARealModel() {
        for (preset in OnboardingPreset.values()) {
            val spec = ModelSpecs.byIdOrNull(preset.modelId)
            assertNotNull("${preset.name} 的模型 ${preset.modelId} 不在 ModelSpecs.all", spec)
            assertTrue(ModelSpecs.all.any { it.id == preset.modelId })
            assertEquals(spec, preset.spec)
            // 文案齐全，且体积与模型表一致（避免两处各说一套）
            assertTrue(preset.title.isNotBlank())
            assertTrue(preset.subtitle.isNotBlank())
            assertTrue("${preset.name} 的徽标体积与 ModelSpecs 不一致", preset.badge.startsWith("${spec!!.packedMb} MB"))
        }
        assertEquals(2, OnboardingPreset.values().size)
    }

    @Test
    fun enableBilingualMatchesAppliedSettings() {
        for (preset in OnboardingPreset.values()) {
            val s = OnboardingFlow.applyPreset(AsrSettings(), preset)
            assertEquals("${preset.name} 的 enableBilingual 与实际设置不一致", preset.enableBilingual, s.bilingualMode)
        }
        assertFalse(OnboardingPreset.LIGHTWEIGHT_FR.enableBilingual)
        assertTrue(OnboardingPreset.BILINGUAL_ZH_FR.enableBilingual)
    }

    @Test
    fun presetCopyIsUserFacingAndBilingualPresetAddsQwen() {
        assertEquals("轻量法语 / 欧语", OnboardingPreset.LIGHTWEIGHT_FR.title)
        assertEquals("147 MB · 省内存", OnboardingPreset.LIGHTWEIGHT_FR.badge)
        assertEquals("中法双语对话", OnboardingPreset.BILINGUAL_ZH_FR.title)
        assertEquals("838 MB · 自动多语", OnboardingPreset.BILINGUAL_ZH_FR.badge)
        assertTrue(OnboardingPreset.LIGHTWEIGHT_FR.subtitle.contains("Canary-180M"))
        assertTrue(OnboardingPreset.BILINGUAL_ZH_FR.subtitle.contains("Qwen3-ASR"))
    }
}

package com.yg.frenchasr.core

/**
 * 首次启动三步引导（Wave 1 / P0-8）的纯逻辑层：不依赖任何 Android 类型，可直接单测。
 *
 * 设计意图：新用户第一次打开 App 时，最大的困惑不是「功能在哪」，而是
 * 「我该下哪个模型」。所以第一步只给两个预设（省内存 / 中法双语），
 * 第二步立刻用内置示例跑通一次，第三步才把麦克风交给用户。
 */

/** 引导的三个步骤：下载模型 → 试跑示例 → 开始说话 */
enum class OnboardingStep { DOWNLOAD_MODEL, TRY_SAMPLE, START_SPEAKING }

/**
 * 起手模型预设：把「选模型」压缩成两个能看懂的选择。
 * 文案里的体积/能力都对齐 [ModelSpecs]，避免和模型管理页说两套话。
 */
enum class OnboardingPreset(
    val modelId: String,
    val enableBilingual: Boolean,
    val title: String,
    val badge: String,
    val subtitle: String
) {
    LIGHTWEIGHT_FR(
        modelId = ModelSpecs.CANARY.id,
        enableBilingual = false,
        title = "轻量法语 / 欧语",
        badge = "147 MB · 省内存",
        subtitle = "Canary-180M · 体积最小，支持法/英/西/德语锁定"
    ),

    BILINGUAL_ZH_FR(
        modelId = ModelSpecs.QWEN.id,
        enableBilingual = true,
        title = "中法双语对话",
        badge = "838 MB · 自动多语",
        subtitle = "Qwen3-ASR · 自动分辨中/法/英并支持术语热词"
    );

    /** 对应的模型描述（id 一定在 [ModelSpecs.all] 里，见单测） */
    val spec: ModelSpec get() = ModelSpecs.byId(modelId)
}

object OnboardingFlow {

    /** 总步数：给「1 / 3」这类角标用 */
    const val TOTAL_STEPS: Int = 3

    /**
     * 启动时是否弹引导：
     * 自动化跑分（autotest）永远不弹，免得挡住设备端脚本；
     * 用户跳过或走完一次就不再弹；
     * 手机上已经有任何可用模型时也不弹（老用户升级上来不该被打断）。
     */
    fun shouldShowOnLaunch(
        onboardingCompleted: Boolean,
        installedModelCount: Int,
        isAutotest: Boolean
    ): Boolean = !isAutotest && !onboardingCompleted && installedModelCount == 0

    /** 有可用模型就直接从「试跑示例」开始，否则先下载 */
    fun initialStep(hasReadyModel: Boolean): OnboardingStep =
        if (hasReadyModel) OnboardingStep.TRY_SAMPLE else OnboardingStep.DOWNLOAD_MODEL

    /** 步骤序号，从 1 开始，与界面角标一致 */
    fun stepNumber(step: OnboardingStep): Int = when (step) {
        OnboardingStep.DOWNLOAD_MODEL -> 1
        OnboardingStep.TRY_SAMPLE -> 2
        OnboardingStep.START_SPEAKING -> 3
    }

    /**
     * 把预设写进设置：
     *  - 轻量档：Canary 必须锁语言（构建期参数），双语关掉；
     *  - 双语档：Qwen 不支持锁语言，只打开双语 A=中 / B=法。
     * 最后统一走 [AsrSettings.sanitized]，越界的字段会被拉回合法区间。
     */
    fun applyPreset(current: AsrSettings, preset: OnboardingPreset): AsrSettings = when (preset) {
        OnboardingPreset.LIGHTWEIGHT_FR -> current.copy(
            modelId = ModelSpecs.CANARY.id,
            language = "fr",
            languageLock = true,
            bilingualMode = false
        ).sanitized()

        OnboardingPreset.BILINGUAL_ZH_FR -> current.copy(
            modelId = ModelSpecs.QWEN.id,
            bilingualMode = true,
            bilingualLangA = "zh",
            bilingualLangB = "fr"
        ).sanitized()
    }
}

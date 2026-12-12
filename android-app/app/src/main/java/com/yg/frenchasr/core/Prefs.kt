package com.yg.frenchasr.core

import android.content.Context

/**
 * 设置持久化：ASR 参数走 JSON，Gemini Key 单独存（本地明文，界面掩码显示）。
 */
class Prefs(ctx: Context) {

    private val sp = ctx.getSharedPreferences("french_asr", Context.MODE_PRIVATE)

    var settings: AsrSettings
        get() {
            val raw = sp.getString(KEY_SETTINGS, null) ?: return AsrSettings()
            return AsrSettings.fromJson(raw).sanitized()
        }
        set(value) {
            sp.edit().putString(KEY_SETTINGS, value.sanitized().toJson()).apply()
        }

    var geminiKey: String
        get() = sp.getString(KEY_GEMINI, "") ?: ""
        set(value) = sp.edit().putString(KEY_GEMINI, value.trim()).apply()

    var geminiKeyRemembered: Boolean
        get() = sp.getBoolean(KEY_GEMINI_SAVE, true)
        set(value) = sp.edit().putBoolean(KEY_GEMINI_SAVE, value).apply()

    /**
     * 云端翻译的隐私确认是否已通过（默认 false）。
     * 只记「用户看过并同意把转写文本发到云端服务商」，与 Key、引擎选择分开存，
     * 这样换引擎 / 清 Key 都不会悄悄把授权重置成「已同意」。
     */
    var cloudTranslateConsented: Boolean
        get() = sp.getBoolean(KEY_CLOUD_CONSENT, false)
        set(value) = sp.edit().putBoolean(KEY_CLOUD_CONSENT, value).apply()

    /** 云端语音识别（音频片段上传）隐私确认是否已通过（默认 false） */
    var cloudAsrConsented: Boolean
        get() = sp.getBoolean(KEY_CLOUD_ASR_CONSENT, false)
        set(value) = sp.edit().putBoolean(KEY_CLOUD_ASR_CONSENT, value).apply()

    /** 首次启动三步引导是否已完成或跳过（默认 false） */
    var onboardingCompleted: Boolean
        get() = sp.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = sp.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    fun hasKey(): Boolean = geminiKey.isNotBlank()

    fun maskedKey(): String {
        val k = geminiKey
        if (k.isBlank()) return "未填写"
        if (k.length <= 8) return "••••"
        return k.take(4) + "…" + k.takeLast(4)
    }

    companion object {
        private const val KEY_SETTINGS = "settings_json"
        private const val KEY_GEMINI = "gemini_api_key"
        private const val KEY_GEMINI_SAVE = "gemini_key_saved"
        private const val KEY_CLOUD_CONSENT = "cloud_translate_consented"
        private const val KEY_CLOUD_ASR_CONSENT = "cloud_asr_consented"
        private const val KEY_ONBOARDING_DONE = "onboarding_completed"
    }
}

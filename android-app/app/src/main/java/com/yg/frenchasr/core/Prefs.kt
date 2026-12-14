package com.yg.frenchasr.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * 设置持久化：ASR 参数走 JSON，Gemini/Cloud Key 使用 Android Keystore AES/GCM。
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
        get() {
            val stored = sp.getString(KEY_GEMINI, "") ?: ""
            if (stored.isBlank()) return ""
            if (stored.startsWith(ENCRYPTED_PREFIX)) return decrypt(stored)
            val legacy = stored.trim()
            if (legacy.isNotEmpty()) encrypt(legacy)?.let { sp.edit().putString(KEY_GEMINI, it).apply() }
            return legacy
        }
        set(value) {
            val trimmed = value.trim()
            val encoded = if (trimmed.isEmpty()) "" else encrypt(trimmed) ?: trimmed
            sp.edit().putString(KEY_GEMINI, encoded).apply()
        }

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

    /** 云端能力总门禁，默认拒绝；网络层仍需显式检查。 */
    var cloudConsentGranted: Boolean
        get() = sp.getBoolean(KEY_CLOUD_CONSENT_GRANTED, false)
        set(value) = sp.edit().putBoolean(KEY_CLOUD_CONSENT_GRANTED, value).apply()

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
        private const val KEY_CLOUD_CONSENT_GRANTED = "cloud_consent_granted"
        private const val KEY_ONBOARDING_DONE = "onboarding_completed"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "french_asr_api_key"
        private const val ENCRYPTED_PREFIX = "v1:"

        private fun keyStoreKey(): javax.crypto.SecretKey? = runCatching {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (store.getKey(KEY_ALIAS, null) ?: KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE
            ).apply {
                init(KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            }.generateKey()) as javax.crypto.SecretKey
        }.getOrNull()

        private fun encrypt(value: String): String? = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey() ?: error("Keystore unavailable"))
            ENCRYPTED_PREFIX + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)
        }.getOrNull()

        private fun decrypt(value: String): String = runCatching {
            val parts = value.removePrefix(ENCRYPTED_PREFIX).split(":", limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyStoreKey() ?: error("Keystore unavailable"),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }
}

package dev.agentdroid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object KeyStoreVault {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "agentdroid_gemini_aes256_gcm"
    private const val PREFS_NAME = "agentdroid_vault_prefs"
    private const val KEY_API_BLOB = "enc_api_key_v1"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_MAX_STEPS = "max_steps_v1"
    private const val KEY_CONSENT = "privacy_consent_v1"
    private const val KEY_LAST_PAUSE_DIAG = "last_pause_diag_v1"
    private const val KEY_LAST_END_DIAG = "last_end_diag_v1"
    private const val KEY_VOICE_TTS_ENABLED = "voice_tts_enabled_v1"
    private const val KEY_AGENT_MEMORY_BLOB = "enc_agent_memory_v1"
    private const val KEY_LIVE_MODEL = "live_model_v1"
    private const val KEY_LIVE_THINKING_LEVEL = "live_thinking_level_v1"
    private const val KEY_LIVE_LEARNING_ENABLED = "live_learning_enabled_v1"
    private const val KEY_LIVE_GAME_MODE_ENABLED = "live_game_mode_enabled_v1"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    const val DEFAULT_MODEL = "gemini-3.8-flash"
    const val DEFAULT_MAX_STEPS = 20
    const val MIN_MAX_STEPS = 1
    const val MAX_MAX_STEPS = 100
    const val DEFAULT_LIVE_MODEL = "gemini-live-1"
    const val ALT_LIVE_MODEL = "gemini-4-live"
    const val THINKING_MINIMAL = "MINIMAL"
    const val THINKING_LOW = "LOW"
    const val THINKING_MEDIUM = "MEDIUM"
    const val DEFAULT_LIVE_THINKING_LEVEL = THINKING_MINIMAL

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) {
            return existing.secretKey
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun encryptString(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Unexpected GCM IV length" }
        val plainBytes = plain.toByteArray(StandardCharsets.UTF_8)
        return try {
            val ciphertext = cipher.doFinal(plainBytes)
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        } finally {
            plainBytes.fill(0)
        }
    }

    private fun decryptString(encoded: String): String? = try {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size <= GCM_IV_BYTES) {
            null
        } else {
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ciphertext)
            try {
                String(plain, StandardCharsets.UTF_8)
            } finally {
                plain.fill(0)
            }
        }
    } catch (_: Exception) {
        null
    }

    fun saveApiKey(context: Context, apiKey: String) {
        val trimmed = apiKey.trim()
        require(trimmed.isNotEmpty()) { "API key must not be empty" }
        val encoded = encryptString(trimmed)
        prefs(context).edit().putString(KEY_API_BLOB, encoded).apply()
    }

    fun hasApiKey(context: Context): Boolean =
        !prefs(context).getString(KEY_API_BLOB, null).isNullOrEmpty()

    /**
     * Decrypts the stored API key transiently into memory for active session or API key testing.
     * Callers must never log, persist, or forward this string through Intents/savedInstanceState.
     */
    fun loadApiKey(context: Context): String? {
        val encoded = prefs(context).getString(KEY_API_BLOB, null) ?: return null
        return decryptString(encoded)
    }

    fun clearApiKey(context: Context) {
        prefs(context).edit().remove(KEY_API_BLOB).apply()
    }

    fun saveModel(context: Context, model: String) {
        val clean = model.trim().ifEmpty { DEFAULT_MODEL }
        prefs(context).edit().putString(KEY_MODEL, clean).apply()
    }

    fun loadModel(context: Context): String =
        prefs(context).getString(KEY_MODEL, DEFAULT_MODEL)?.trim().orEmpty().ifEmpty { DEFAULT_MODEL }

    fun saveMaxSteps(context: Context, maxSteps: Int) {
        val clean = maxSteps.coerceIn(MIN_MAX_STEPS, MAX_MAX_STEPS)
        prefs(context).edit().putInt(KEY_MAX_STEPS, clean).apply()
    }

    fun loadMaxSteps(context: Context): Int {
        val raw = prefs(context).getInt(KEY_MAX_STEPS, DEFAULT_MAX_STEPS)
        return raw.coerceIn(MIN_MAX_STEPS, MAX_MAX_STEPS)
    }

    fun setConsentGranted(context: Context, granted: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONSENT, granted).apply()
    }

    fun isConsentGranted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONSENT, false)

    fun saveLastPauseDiag(context: Context, summary: String) {
        prefs(context).edit().putString(KEY_LAST_PAUSE_DIAG, summary.take(160)).apply()
    }

    fun loadLastPauseDiag(context: Context): String =
        prefs(context).getString(KEY_LAST_PAUSE_DIAG, "None").orEmpty().ifEmpty { "None" }

    fun saveLastEndDiag(context: Context, summary: String) {
        prefs(context).edit().putString(KEY_LAST_END_DIAG, summary.take(160)).apply()
    }

    fun loadLastEndDiag(context: Context): String =
        prefs(context).getString(KEY_LAST_END_DIAG, "None").orEmpty().ifEmpty { "None" }

    fun saveVoiceTtsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_TTS_ENABLED, enabled).apply()
    }

    fun isVoiceTtsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_TTS_ENABLED, true)

    fun saveEncryptedMemoryJson(context: Context, json: String): Boolean = try {
        val encoded = encryptString(json)
        prefs(context).edit().putString(KEY_AGENT_MEMORY_BLOB, encoded).apply()
        true
    } catch (_: Exception) {
        // Fail-closed: never fall back to plaintext SharedPreferences.
        false
    }

    fun loadEncryptedMemoryJson(context: Context): String? {
        val encoded = prefs(context).getString(KEY_AGENT_MEMORY_BLOB, null) ?: return null
        return decryptString(encoded)
    }

    fun clearEncryptedMemory(context: Context) {
        prefs(context).edit().remove(KEY_AGENT_MEMORY_BLOB).apply()
    }

    fun normalizeLiveModel(raw: String?): String = when (raw?.trim()?.lowercase()) {
        ALT_LIVE_MODEL -> ALT_LIVE_MODEL
        else -> DEFAULT_LIVE_MODEL
    }

    fun saveLiveModel(context: Context, model: String) {
        val clean = normalizeLiveModel(model)
        prefs(context).edit().putString(KEY_LIVE_MODEL, clean).apply()
    }

    fun loadLiveModel(context: Context): String =
        normalizeLiveModel(prefs(context).getString(KEY_LIVE_MODEL, DEFAULT_LIVE_MODEL))

    fun normalizeLiveThinkingLevel(raw: String?): String = when (raw?.trim()?.uppercase()) {
        THINKING_MINIMAL -> THINKING_MINIMAL
        THINKING_LOW -> THINKING_LOW
        THINKING_MEDIUM -> THINKING_MEDIUM
        else -> DEFAULT_LIVE_THINKING_LEVEL
    }

    fun saveLiveThinkingLevel(context: Context, level: String) {
        val clean = normalizeLiveThinkingLevel(level)
        prefs(context).edit().putString(KEY_LIVE_THINKING_LEVEL, clean).apply()
    }

    fun loadLiveThinkingLevel(context: Context): String =
        normalizeLiveThinkingLevel(prefs(context).getString(KEY_LIVE_THINKING_LEVEL, DEFAULT_LIVE_THINKING_LEVEL))

    fun saveLiveLearningEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_LEARNING_ENABLED, enabled).apply()
    }

    fun isLiveLearningEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIVE_LEARNING_ENABLED, true)

    fun saveLiveGameModeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_GAME_MODE_ENABLED, enabled).apply()
    }

    fun isLiveGameModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIVE_GAME_MODE_ENABLED, false)
}

package com.mobilerun.portal.skydive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Gemini settings: the user's API key is encrypted with an Android Keystore AES key and kept in
 * private SharedPreferences. The key is never logged or written to disk in plain text.
 */
internal object GeminiConfig {
    private const val TAG = "GeminiConfig"
    private const val PREFS = "mobilerun_gemini"
    private const val KEY_ALIAS = "mobilerun_gemini_api_key_v1"
    private const val KEY_STORE = "AndroidKeyStore"
    private const val API_KEY = "api_key"
    private const val MODEL = "model"
    private const val IV_LEN = 12

    @Volatile private var cachedKey: String? = null
    @Volatile private var cached = false

    fun hasApiKey(context: Context): Boolean = !apiKey(context).isNullOrBlank()

    fun apiKey(context: Context): String? {
        if (cached) return cachedKey
        synchronized(this) {
            if (cached) return cachedKey
            val app = context.applicationContext
            val stored = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(API_KEY, null)
            cachedKey = if (stored.isNullOrBlank()) null else runCatching { decrypt(stored) }
                .onFailure { Log.w(TAG, "Stored Gemini API key unreadable; clearing it") }
                .getOrNull()
            if (stored != null && cachedKey == null) clear(app)
            cached = true
            return cachedKey
        }
    }

    fun setApiKey(context: Context, apiKey: String) {
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Gemini API key is empty" }
        val app = context.applicationContext
        val sealed = encrypt(key)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(API_KEY, sealed).apply()
        synchronized(this) {
            cachedKey = key
            cached = true
        }
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(API_KEY).apply()
        synchronized(this) {
            cachedKey = null
            cached = true
        }
    }

    // Defaults saved by the first Gemini build; they are outdated or retired now, so move them forward.
    private val LEGACY_MODELS = setOf(
        "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-pro", "gemini-flash-latest",
    )

    fun model(context: Context): String {
        val value = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(MODEL, GeminiApiClient.DEFAULT_MODEL).orEmpty().trim()
        if (value in LEGACY_MODELS) return GeminiApiClient.DEFAULT_MODEL
        return if (value.matches(Regex("[A-Za-z0-9._-]{1,80}"))) value else GeminiApiClient.DEFAULT_MODEL
    }

    fun setModel(context: Context, model: String) {
        val value = model.trim().ifEmpty { GeminiApiClient.DEFAULT_MODEL }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(MODEL, if (value in LEGACY_MODELS) GeminiApiClient.DEFAULT_MODEL else value).apply()
    }

    /** The real-time call model. A saved Gemini Live model overrides the default; anything else maps to Live 1. */
    fun liveModel(context: Context): String {
        val saved = model(context)
        return if (saved.contains("live", ignoreCase = true)) saved else DEFAULT_LIVE_MODEL
    }

    const val DEFAULT_LIVE_MODEL = "gemini-live-1"

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance(KEY_STORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE).apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val sealed = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val sealed = Base64.decode(stored, Base64.NO_WRAP)
        require(sealed.size > IV_LEN) { "Sealed value is too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, sealed, 0, IV_LEN))
        return String(cipher.doFinal(sealed, IV_LEN, sealed.size - IV_LEN), Charsets.UTF_8)
    }
}

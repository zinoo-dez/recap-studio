package studio.recap.android.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class StoredAuthTokens(
    val accessToken: String,
    val refreshToken: String,
)

interface SecretStore {
    fun saveGeminiApiKey(apiKey: String)
    fun loadGeminiApiKey(): String?
    fun clearGeminiApiKey()
    fun hasGeminiApiKey(): Boolean

    fun saveAuthTokens(accessToken: String, refreshToken: String) {}
    fun loadAuthTokens(): StoredAuthTokens? = null
    fun clearAuthTokens() {}
}

/**
 * Hardware-backed Android Keystore (AES-256-GCM) storage for sensitive API keys and auth tokens.
 * Never persists plaintext credentials in SharedPreferences.
 */
class AndroidKeystoreSecretStore(context: Context) : SecretStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveGeminiApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearGeminiApiKey()
            return
        }
        prefs.edit().putString(KEY_GEMINI_API_ENC, encryptToBase64(trimmed)).apply()
    }

    override fun loadGeminiApiKey(): String? = decryptFromPref(KEY_GEMINI_API_ENC)

    override fun clearGeminiApiKey() {
        prefs.edit().remove(KEY_GEMINI_API_ENC).apply()
    }

    override fun hasGeminiApiKey(): Boolean = prefs.contains(KEY_GEMINI_API_ENC)

    override fun saveAuthTokens(accessToken: String, refreshToken: String) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN_ENC, encryptToBase64(accessToken.trim()))
            .putString(KEY_REFRESH_TOKEN_ENC, encryptToBase64(refreshToken.trim()))
            .apply()
    }

    override fun loadAuthTokens(): StoredAuthTokens? {
        val access = decryptFromPref(KEY_ACCESS_TOKEN_ENC) ?: return null
        val refresh = decryptFromPref(KEY_REFRESH_TOKEN_ENC) ?: return null
        return StoredAuthTokens(access, refresh)
    }

    override fun clearAuthTokens() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN_ENC)
            .remove(KEY_REFRESH_TOKEN_ENC)
            .apply()
    }

    private fun encryptToBase64(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptFromPref(prefKey: String): String? {
        val encoded = prefs.getString(prefKey, null) ?: return null
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "recap_studio_gemini_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFS_NAME = "recap_studio_secure_vault"
        private const val KEY_GEMINI_API_ENC = "gemini_api_key_enc"
        private const val KEY_ACCESS_TOKEN_ENC = "auth_access_token_enc"
        private const val KEY_REFRESH_TOKEN_ENC = "auth_refresh_token_enc"
    }
}

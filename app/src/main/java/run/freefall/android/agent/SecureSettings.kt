package run.freefall.android.agent

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.EngineBackend
import run.freefall.android.protocol.StandaloneProvider

/**
 * Stores Freefall Android configuration and API keys in EncryptedSharedPreferences (Android Keystore).
 */
class SecureSettings(context: Context) {
    private val prefs: SharedPreferences = createPrefs(context.applicationContext)

    var backend: EngineBackend
        get() = EngineBackend.fromId(prefs.getString(KEY_BACKEND, EngineBackend.STANDALONE.id))
        set(value) = prefs.edit().putString(KEY_BACKEND, value.id).apply()

    var provider: StandaloneProvider
        get() = StandaloneProvider.fromId(prefs.getString(KEY_PROVIDER, StandaloneProvider.DEMO.id))
        set(value) = prefs.edit().putString(KEY_PROVIDER, value.id).apply()

    var model: String
        get() = prefs.getString(KEY_MODEL, null)?.takeIf { it.isNotBlank() } ?: provider.defaultModel
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    var mode: AgentMode
        get() = AgentMode.fromWire(prefs.getString(KEY_MODE, AgentMode.DRY_RUN.wire))
        set(value) = prefs.edit().putString(KEY_MODE, value.wire).apply()

    var brainUrl: String
        get() = prefs.getString(KEY_BRAIN_URL, "ws://192.168.1.100:8765/v1/session") ?: "ws://192.168.1.100:8765/v1/session"
        set(value) = prefs.edit().putString(KEY_BRAIN_URL, value.trim()).apply()

    var maxWidth: Int
        get() = prefs.getInt(KEY_MAX_WIDTH, 1080).coerceIn(320, 1920)
        set(value) = prefs.edit().putInt(KEY_MAX_WIDTH, value.coerceIn(320, 1920)).apply()

    var speakResponses: Boolean
        get() = prefs.getBoolean(KEY_SPEAK_RESPONSES, true)
        set(value) = prefs.edit().putBoolean(KEY_SPEAK_RESPONSES, value).apply()

    var driveConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_DRIVE_CONSENT, false)
        set(value) = prefs.edit().putBoolean(KEY_DRIVE_CONSENT, value).apply()

    fun getApiKey(provider: StandaloneProvider): String =
        prefs.getString("api_key_${provider.id}", "").orEmpty()

    fun setApiKey(provider: StandaloneProvider, key: String) {
        prefs.edit().putString("api_key_${provider.id}", key.trim()).apply()
    }

    fun isPrivacyAcceptedFor(provider: StandaloneProvider): Boolean =
        !provider.requiresKey || prefs.getBoolean("consent_${provider.id}", false)

    fun setPrivacyAcceptedFor(provider: StandaloneProvider, accepted: Boolean) {
        prefs.edit().putBoolean("consent_${provider.id}", accepted).apply()
    }

    fun clearAllKeysAndConsent() {
        val editor = prefs.edit()
        StandaloneProvider.entries.forEach {
            editor.remove("api_key_${it.id}")
            editor.remove("consent_${it.id}")
        }
        editor.putBoolean(KEY_DRIVE_CONSENT, false)
        editor.apply()
    }

    companion object {
        private const val PREF_FILE = "freefall_secure_prefs"
        private const val KEY_BACKEND = "backend"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_MODEL = "model"
        private const val KEY_MODE = "mode"
        private const val KEY_BRAIN_URL = "brain_url"
        private const val KEY_MAX_WIDTH = "max_width"
        private const val KEY_SPEAK_RESPONSES = "speak_responses"
        private const val KEY_DRIVE_CONSENT = "drive_consent"

        private fun createPrefs(context: Context): SharedPreferences = runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREF_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse {
            context.getSharedPreferences("${PREF_FILE}_fallback", Context.MODE_PRIVATE)
        }
    }
}

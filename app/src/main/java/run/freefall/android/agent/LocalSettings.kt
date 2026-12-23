package run.freefall.android.agent

import android.content.Context
import android.content.SharedPreferences
import run.freefall.android.protocol.AgentMode

/**
 * Minimal offline-only preferences. Stores NO API keys, NO tokens, NO URLs, and NO user text.
 */
class LocalSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    var mode: AgentMode
        get() = AgentMode.fromWire(prefs.getString(KEY_MODE, AgentMode.DRY_RUN.wire))
        set(value) = prefs.edit().putString(KEY_MODE, value.wire).apply()

    var speakResponses: Boolean
        get() = prefs.getBoolean(KEY_SPEAK_RESPONSES, true)
        set(value) = prefs.edit().putBoolean(KEY_SPEAK_RESPONSES, value).apply()

    var driveConsentAccepted: Boolean
        get() = prefs.getBoolean(KEY_DRIVE_CONSENT, false)
        set(value) = prefs.edit().putBoolean(KEY_DRIVE_CONSENT, value).apply()

    fun resetAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREF_FILE = "freefall_local_settings"
        private const val KEY_MODE = "mode"
        private const val KEY_SPEAK_RESPONSES = "speak_responses"
        private const val KEY_DRIVE_CONSENT = "drive_consent"
    }
}

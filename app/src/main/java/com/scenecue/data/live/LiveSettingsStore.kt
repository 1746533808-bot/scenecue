package com.scenecue.data.live

import android.content.Context

/**
 * G1 debug/test settings for direct Live API access. Stored in app-private SharedPreferences;
 * the key is never logged, committed or written into BuildConfig. Release UI hides the entry.
 */
data class LiveSettings(
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = DEFAULT_MODEL,
    val planningModel: String = "",
    val apiKey: String = "",
    val useMock: Boolean = true
) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()

    /** Missing key always falls back to mock, even if the toggle says otherwise. */
    val isMockEffective: Boolean get() = useMock || apiKey.isBlank()

    /**
     * Dual-model strategy: allows configuring a heavier reasoning model for upfront
     * planning/dialogue while keeping [model] on a low-latency vision model for live framing.
     * Falls back to [model] when unset.
     */
    val effectivePlanningModel: String get() = planningModel.trim().ifBlank { model }

    val maskedKey: String get() = if (apiKey.isBlank()) "未配置" else "已配置（••••••）"

    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com"
        const val DEFAULT_MODEL = "deepseek-flash"
    }
}

interface LiveSettingsStore {
    fun load(): LiveSettings
    fun save(settings: LiveSettings)
}

class PrefsLiveSettingsStore(context: Context) : LiveSettingsStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): LiveSettings = LiveSettings(
        baseUrl = prefs.getString(KEY_BASE_URL, null)
            ?.takeIf { it.isNotBlank() } ?: LiveSettings.DEFAULT_BASE_URL,
        model = prefs.getString(KEY_MODEL, null)
            ?.takeIf { it.isNotBlank() } ?: LiveSettings.DEFAULT_MODEL,
        planningModel = prefs.getString(KEY_PLANNING_MODEL, "") ?: "",
        apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
        useMock = prefs.getBoolean(KEY_USE_MOCK, true)
    )

    override fun save(settings: LiveSettings) {
        prefs.edit()
            .putString(
                KEY_BASE_URL,
                settings.baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL }
            )
            .putString(
                KEY_MODEL,
                settings.model.trim().ifBlank { LiveSettings.DEFAULT_MODEL }
            )
            .putString(KEY_PLANNING_MODEL, settings.planningModel.trim())
            .putString(KEY_API_KEY, settings.apiKey.trim())
            .putBoolean(KEY_USE_MOCK, settings.useMock)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "scenecue_live_settings"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MODEL = "model"
        private const val KEY_PLANNING_MODEL = "planning_model"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_USE_MOCK = "use_mock"
    }
}

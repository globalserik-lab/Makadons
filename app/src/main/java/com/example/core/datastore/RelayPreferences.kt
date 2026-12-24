package com.example.core.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.net.URI

private val Context.makadonRelayPrefs: DataStore<Preferences> by preferencesDataStore(name = "makadon_relay_settings")

data class RelayConfig(
    val enabled: Boolean = false,
    val baseUrl: String = DEFAULT_BASE_URL,
    val userOverrideEnabled: Boolean = false,
) {
    val isActive: Boolean
        get() = enabled && isValidHttpsBaseUrl(baseUrl)

    val isUsingDefaultUrl: Boolean
        get() = normalizeBaseUrl(baseUrl).equals(normalizeBaseUrl(DEFAULT_BASE_URL), ignoreCase = true)

    companion object {
        /** Built-in default PythonAnywhere HTTPS relay URL for MAKADON 0.2.2+. */
        const val DEFAULT_BASE_URL = "https://SerikGlobalMaka.pythonanywhere.com"

        fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

        fun isValidHttpsBaseUrl(raw: String): Boolean {
            val cleaned = normalizeBaseUrl(raw)
            if (cleaned.isEmpty() || !cleaned.startsWith("https://", ignoreCase = true)) return false
            return runCatching {
                val uri = URI(cleaned)
                uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
            }.getOrDefault(false)
        }
    }
}

class RelayPreferences internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.makadonRelayPrefs)

    private val enabledKey = booleanPreferencesKey("relay_enabled")
    private val baseUrlKey = stringPreferencesKey("relay_base_url")
    private val userOverrideEnabledKey = booleanPreferencesKey("relay_user_override_enabled")

    val configFlow: Flow<RelayConfig> = dataStore.data.map { prefs ->
        val storedUrl = prefs[baseUrlKey]
        val resolvedUrl = if (storedUrl == null) RelayConfig.DEFAULT_BASE_URL else storedUrl
        RelayConfig(
            enabled = prefs[enabledKey] ?: false,
            baseUrl = resolvedUrl,
            userOverrideEnabled = prefs[userOverrideEnabledKey] ?: false,
        )
    }

    suspend fun currentConfig(): RelayConfig = configFlow.first()

    /**
     * Persists the built-in default URL on fresh installs so it is saved and pre-filled
     * immediately without requiring manual user input. Never overwrites a custom URL.
     */
    suspend fun ensureDefaultSeeded(): RelayConfig {
        dataStore.edit { prefs ->
            if (!prefs.contains(baseUrlKey)) {
                prefs[baseUrlKey] = RelayConfig.DEFAULT_BASE_URL
            }
        }
        return currentConfig()
    }

    /** Explicit user toggle from Settings UI; persists across restarts and prevents auto-override. */
    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[enabledKey] = enabled
            prefs[userOverrideEnabledKey] = true
        }
    }

    /**
     * Enables the relay automatically for new installations once configuration/health verification
     * succeeds. Respects any prior explicit user toggle.
     */
    suspend fun enableAutomaticallyIfAllowed(): Boolean {
        var applied = false
        dataStore.edit { prefs ->
            val hasOverride = prefs[userOverrideEnabledKey] ?: false
            val url = prefs[baseUrlKey] ?: RelayConfig.DEFAULT_BASE_URL
            if (!hasOverride && RelayConfig.isValidHttpsBaseUrl(url)) {
                if (!prefs.contains(baseUrlKey)) {
                    prefs[baseUrlKey] = RelayConfig.DEFAULT_BASE_URL
                }
                prefs[enabledKey] = true
                applied = true
            }
        }
        return applied
    }

    suspend fun saveBaseUrl(rawUrl: String): Result<String> {
        val cleaned = RelayConfig.normalizeBaseUrl(rawUrl)
        if (cleaned.isNotEmpty() && !RelayConfig.isValidHttpsBaseUrl(cleaned)) {
            return Result.failure(IllegalArgumentException("Relay URL must start with https:// (e.g. https://SerikGlobalMaka.pythonanywhere.com)."))
        }
        dataStore.edit { prefs ->
            prefs[baseUrlKey] = cleaned
            if (cleaned.isEmpty()) {
                prefs[enabledKey] = false
                prefs[userOverrideEnabledKey] = true
            }
        }
        return Result.success(cleaned)
    }

    /** Restores the built-in default PythonAnywhere URL and clears any manual disable override. */
    suspend fun resetToDefault(): RelayConfig {
        dataStore.edit { prefs ->
            prefs[baseUrlKey] = RelayConfig.DEFAULT_BASE_URL
            prefs[userOverrideEnabledKey] = false
            prefs[enabledKey] = false
        }
        return currentConfig()
    }
}

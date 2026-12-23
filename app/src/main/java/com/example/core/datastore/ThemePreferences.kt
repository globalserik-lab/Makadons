package com.example.core.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.makadonPrefs: DataStore<Preferences> by preferencesDataStore(name = "makadon_settings")

class ThemePreferences(private val context: Context) {
    private val themeModeKey = stringPreferencesKey("theme_mode")
    private val compactBubblesKey = booleanPreferencesKey("compact_bubbles")

    val themeMode: Flow<ThemeMode> = context.makadonPrefs.data.map { prefs ->
        val raw = prefs[themeModeKey]
        enumValues<ThemeMode>().firstOrNull { it.name == raw } ?: ThemeMode.SYSTEM
    }

    val compactBubbles: Flow<Boolean> = context.makadonPrefs.data.map { prefs ->
        prefs[compactBubblesKey] ?: false
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.makadonPrefs.edit { prefs ->
            prefs[themeModeKey] = mode.name
        }
    }

    suspend fun setCompactBubbles(compact: Boolean) {
        context.makadonPrefs.edit { prefs ->
            prefs[compactBubblesKey] = compact
        }
    }
}

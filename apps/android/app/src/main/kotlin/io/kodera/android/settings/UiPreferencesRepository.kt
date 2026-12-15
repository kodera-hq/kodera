package io.kodera.android.settings

import android.content.Context
import androidx.core.content.edit
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemePreference(val storageValue: String) {
    DARK("dark"),
    BLACK("black"),
    LIGHT("light"),
    SYSTEM("system");

    fun resolveTheme(systemDarkTheme: Boolean): KoderaTokens.Theme = when (this) {
        DARK -> KoderaTokens.Theme.Dark
        BLACK -> KoderaTokens.Theme.Black
        LIGHT -> KoderaTokens.Theme.Light
        SYSTEM -> if (systemDarkTheme) KoderaTokens.Theme.Dark else KoderaTokens.Theme.Light
    }

    companion object {
        val Default: ThemePreference = DARK

        fun fromStorage(raw: String?): ThemePreference = entries.firstOrNull { it.storageValue == raw } ?: Default
    }
}

interface UiPreferencesStore {
    val themePreference: StateFlow<ThemePreference>
    fun setThemePreference(preference: ThemePreference)
}

interface KeyValueBacking {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

/** Device-level appearance preferences outlive the signed-in session. */
class UiPreferencesRepository(private val backing: KeyValueBacking) : UiPreferencesStore {
    constructor(context: Context) : this(SharedPreferencesBacking(context))

    private val currentTheme = MutableStateFlow(ThemePreference.fromStorage(backing.getString(THEME_KEY)))
    override val themePreference: StateFlow<ThemePreference> = currentTheme.asStateFlow()

    @Synchronized
    override fun setThemePreference(preference: ThemePreference) {
        backing.putString(THEME_KEY, preference.storageValue)
        currentTheme.value = preference
    }

    private class SharedPreferencesBacking(context: Context) : KeyValueBacking {
        private val preferences = context.applicationContext.getSharedPreferences("kodera_ui_prefs", Context.MODE_PRIVATE)

        override fun getString(key: String): String? = preferences.getString(key, null)

        override fun putString(key: String, value: String) {
            preferences.edit { putString(key, value) }
        }
    }

    companion object {
        private const val THEME_KEY = "theme_preference"
        @Volatile private var instance: UiPreferencesRepository? = null

        fun get(context: Context): UiPreferencesRepository = instance ?: synchronized(this) {
            instance ?: UiPreferencesRepository(context.applicationContext).also { instance = it }
        }
    }
}

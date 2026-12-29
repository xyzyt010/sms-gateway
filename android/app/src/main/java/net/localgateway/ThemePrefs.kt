package net.localgateway

import android.content.Context

/**
 * Non-secret UI preference: dark theme is the default, light theme optional.
 * Stored in plain SharedPreferences (no personal data). Applied in
 * MainActivity.onCreate() via setTheme() and recreate() on change.
 */
object ThemePrefs {

    private const val PREFS = "smsgateway_ui"
    private const val KEY_DARK = "dark_theme"

    fun isDark(context: Context): Boolean = try {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK, true)
    } catch (_: Throwable) {
        true
    }

    fun setDark(context: Context, dark: Boolean) {
        try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DARK, dark)
                .apply()
        } catch (_: Throwable) {
            // Preference persistence is best-effort; the current session
            // already applied the theme before recreate().
        }
    }
}

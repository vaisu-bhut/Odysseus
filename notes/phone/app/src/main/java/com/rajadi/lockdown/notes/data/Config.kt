package com.rajadi.lockdown.notes.data

import android.content.Context
import com.rajadi.lockdown.notes.BuildConfig

data class NotesConfig(val url: String, val token: String)

/** Where the notes service is and the phone's token. Kept in app-private storage (backups are off). */
object Config {
    private const val PREFS = "notes_config"
    private const val KEY_URL = "url"
    private const val KEY_TOKEN = "token"

    /** The settings, or null when there are none or they cannot work in this build (http:// in a release build). */
    fun load(context: Context): NotesConfig? = stored(context)?.takeIf { problemWith(it.url, it.token) == null }

    /** Whatever was saved, even if it cannot be used, so Settings can show it for fixing. */
    fun stored(context: Context): NotesConfig? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, null)
        val token = prefs.getString(KEY_TOKEN, null)
        if (url.isNullOrBlank() || token.isNullOrBlank()) return null
        return NotesConfig(url, token)
    }

    fun save(context: Context, url: String, token: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, normalize(url))
            .putString(KEY_TOKEN, token.trim())
            .commit()
    }

    fun normalize(url: String): String = url.trim().trimEnd('/')

    /** Release builds need HTTPS. Debug builds may also use http:// for the local test server. */
    fun problemWith(url: String, token: String): String? {
        val u = normalize(url)
        return when {
            u.isEmpty() -> "Enter the notes address."
            u.startsWith("https://") -> if (token.isBlank()) "Enter the phone token." else null
            u.startsWith("http://") && BuildConfig.DEBUG -> if (token.isBlank()) "Enter the phone token." else null
            else -> "The address must start with https://"
        }
    }
}

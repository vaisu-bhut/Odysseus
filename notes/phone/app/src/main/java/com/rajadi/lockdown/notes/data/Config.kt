package com.rajadi.lockdown.notes.data

import android.content.Context
import com.rajadi.lockdown.notes.BuildConfig
import java.net.URI
import java.util.Locale

data class NotesConfig(val url: String, val token: String)

/** Where the notes service is and the phone's token. Kept in app-private storage (backups are off). */
object Config {
    private const val PREFS = "notes_config"
    private const val KEY_URL = "url"
    private const val KEY_TOKEN = "token"

    /** Plain http:// can reach only these, in debug builds (res/xml/network_security_config.xml in src/debug). */
    private val PLAIN_HTTP_HOSTS = setOf("10.0.2.2", "127.0.0.1", "localhost")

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

    /**
     * Saves them. True when this is a different address than the one saved before: notes marked
     * synced were synced to that other service, so the caller sends them all again.
     */
    fun save(context: Context, url: String, token: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = prefs.getString(KEY_URL, null)
        val after = normalize(url)
        prefs.edit()
            .putString(KEY_URL, after)
            .putString(KEY_TOKEN, token.trim())
            .commit()
        return before != null && !before.equals(after, ignoreCase = true)
    }

    fun normalize(url: String): String = url.trim().trimEnd('/')

    /**
     * Release builds need HTTPS. Debug builds may also use http:// for the local test server, but
     * only to the hosts the debug network rules allow: any other http:// address could never connect.
     * The token goes in a request header, so it must be printable ASCII with no spaces.
     */
    fun problemWith(url: String, token: String, debug: Boolean = BuildConfig.DEBUG): String? {
        val u = normalize(url)
        val t = token.trim()
        return when {
            u.isEmpty() -> "Enter the notes address."
            u.startsWith("https://") -> null
            u.startsWith("http://") && debug ->
                if (hostOf(u) in PLAIN_HTTP_HOSTS) null
                else "Plain http:// works only for the test server on this PC (10.0.2.2, 127.0.0.1 or localhost). Use https://."
            else -> "The address must start with https://"
        } ?: when {
            t.isEmpty() -> "Enter the phone token."
            t.any { it < '!' || it > '~' } -> "The token has a space or a character that cannot be sent. Paste it again."
            else -> null
        }
    }

    private fun hostOf(url: String): String? = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull()
}

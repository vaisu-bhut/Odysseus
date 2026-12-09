package com.rajadi.lockdown.firewall

import android.content.Context

/**
 * The packages routed around the firewall, and which of them get internet breaks (your apps).
 * Everything else has no network. Written by each policy pass.
 */
object FirewallConfig {
    private const val PREFS = "keeper_firewall"
    private const val KEY_ALLOWED = "allowed"
    private const val KEY_BREAK_APPS = "break_apps"

    fun save(context: Context, packages: Set<String>, breakApps: Set<String> = emptySet()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_ALLOWED, HashSet(packages))
            .putStringSet(KEY_BREAK_APPS, HashSet(breakApps))
            .commit()
    }

    fun load(context: Context): Set<String> = strings(context, KEY_ALLOWED)

    /** Your apps: online, with internet breaks. Also the apps the home screen lists after the built-in ones. */
    fun loadBreakApps(context: Context): Set<String> = strings(context, KEY_BREAK_APPS)

    private fun strings(context: Context, key: String): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(key, emptySet())
            ?.toSet()
            ?: emptySet()
}

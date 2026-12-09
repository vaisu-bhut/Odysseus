package com.odysseus.firewall

import android.content.Context

/**
 * The apps that get internet breaks, written by each policy pass. The firewall puts one of them
 * inside its tunnel while it is on a break; the home screen marks them.
 */
object FirewallConfig {
    private const val PREFS = "odysseus_firewall"
    private const val KEY_BREAK_APPS = "break_apps"

    fun save(context: Context, breakApps: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_BREAK_APPS, HashSet(breakApps))
            .commit()
    }

    fun loadBreakApps(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_BREAK_APPS, emptySet())
            ?.toSet()
            ?: emptySet()
}

package com.rajadi.lockdown.firewall

import android.content.Context

/** The packages routed around the firewall. Everything else has no network. */
object FirewallConfig {
    private const val PREFS = "keeper_firewall"
    private const val KEY_ALLOWED = "allowed"

    fun save(context: Context, packages: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_ALLOWED, HashSet(packages))
            .commit()
    }

    fun load(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ALLOWED, emptySet())
            ?.toSet()
            ?: emptySet()
}

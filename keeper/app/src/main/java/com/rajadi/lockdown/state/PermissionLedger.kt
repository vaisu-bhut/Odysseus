package com.rajadi.lockdown.state

import android.content.Context

/**
 * Remembers every permission Keeper took away that the app or service actually had, so
 * Remove lockdown can give each one back. Entries are "package|permission".
 */
object PermissionLedger {
    private const val PREFS = "keeper_permission_ledger"
    private const val KEY = "taken"

    /**
     * Adds (package, permission) pairs, with commit. Keeper calls it for each package before it
     * denies anything, so a pass that stops halfway cannot lose what it took.
     */
    fun recordAll(context: Context, taken: Collection<Pair<String, String>>) {
        if (taken.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val merged = HashSet(prefs.getStringSet(KEY, emptySet()) ?: emptySet())
        if (!merged.addAll(taken.map { (pkg, perm) -> "$pkg|$perm" })) return
        prefs.edit().putStringSet(KEY, merged).commit()
    }

    /** After Remove lockdown: keeps only the pairs that could not be given back, for the next try. */
    fun keepOnly(context: Context, left: Collection<Pair<String, String>>) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY, left.map { (pkg, perm) -> "$pkg|$perm" }.toSet())
            .commit()
    }

    fun all(context: Context): List<Pair<String, String>> =
        (context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()) ?: emptySet())
            .mapNotNull { entry ->
                val pkg = entry.substringBefore('|', "")
                val perm = entry.substringAfter('|', "")
                if (pkg.isEmpty() || perm.isEmpty()) null else pkg to perm
            }
}

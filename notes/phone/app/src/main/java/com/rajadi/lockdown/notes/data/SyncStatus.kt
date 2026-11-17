package com.rajadi.lockdown.notes.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the last sync try went, so the list can say why changes are still waiting. */
object SyncStatus {
    data class Try(val at: Long, val problem: String?)

    private const val PREFS = "notes_sync"
    private val state = MutableStateFlow<Try?>(null)
    val last: StateFlow<Try?> = state

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong("at", 0)
        state.value = if (at == 0L) null else Try(at, prefs.getString("problem", null))
        loaded = true
    }

    /** [problem] is null when everything went. */
    fun record(context: Context, problem: String?) {
        val t = Try(System.currentTimeMillis(), problem)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong("at", t.at).putString("problem", problem).apply()
        state.value = t
        loaded = true
    }
}

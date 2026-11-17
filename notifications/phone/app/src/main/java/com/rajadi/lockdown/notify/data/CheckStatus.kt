package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the last inbox check went, so the Inbox tab can say why nothing new is coming in. */
object CheckStatus {
    data class Check(val at: Long, val problem: String?)

    private const val PREFS = "notify_check"
    private val state = MutableStateFlow<Check?>(null)
    val last: StateFlow<Check?> = state

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong("at", 0)
        state.value = if (at == 0L) null else Check(at, prefs.getString("problem", null))
        loaded = true
    }

    /** [problem] is null when the check went through. */
    fun record(context: Context, problem: String?) {
        val c = Check(System.currentTimeMillis(), problem)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong("at", c.at).putString("problem", problem).apply()
        state.value = c
        loaded = true
    }
}

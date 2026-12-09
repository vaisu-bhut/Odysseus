package com.odysseus.state

import android.content.Context
import com.odysseus.enforce.Report

/** Whether the phone is locked, plus what the last pass did. */
class OdysseusState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("odysseus_state", Context.MODE_PRIVATE)

    /** True after "Lock this phone". Boot and package changes only re-apply the policy when locked. */
    var locked: Boolean
        get() = prefs.getBoolean(KEY_LOCKED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LOCKED, value).commit()
        }

    val lastApplyAt: Long get() = prefs.getLong(KEY_LAST_APPLY, 0L)
    val lastReason: String get() = prefs.getString(KEY_REASON, "") ?: ""

    /** The default Phone and Messages apps when the last pass ran (see Enforcer.defaultsKey). */
    val lastDefaults: String get() = prefs.getString(KEY_DEFAULTS, "") ?: ""

    fun saveReport(report: Report, reason: String, defaults: String) {
        prefs.edit()
            .putString(KEY_REPORT, report.toJson())
            .putString(KEY_REASON, reason)
            .putString(KEY_DEFAULTS, defaults)
            .putLong(KEY_LAST_APPLY, report.createdAt)
            .apply()
    }

    fun lastReport(): Report? =
        prefs.getString(KEY_REPORT, null)?.let { runCatching { Report.fromJson(it) }.getOrNull() }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_LOCKED = "locked"
        const val KEY_LAST_APPLY = "last_apply"
        const val KEY_REASON = "last_reason"
        const val KEY_DEFAULTS = "last_defaults"
        const val KEY_REPORT = "report"
    }
}

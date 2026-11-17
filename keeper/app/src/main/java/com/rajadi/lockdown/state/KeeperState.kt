package com.rajadi.lockdown.state

import android.content.Context
import com.rajadi.lockdown.enforce.Report

/** Switches set from the Admin screen, plus the last report. */
class KeeperState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("keeper_state", Context.MODE_PRIVATE)

    /** True after "Lock this phone". Boot and package changes only re-apply the policy when locked. */
    var locked: Boolean
        get() = prefs.getBoolean(KEY_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCKED, value).apply()

    /** Lifts the install block, for adding the Notifications and Notes apps. */
    var allowInstalls: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_INSTALLS, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_INSTALLS, value).apply()

    /** Lets Google Maps reach the internet so it can download or refresh offline areas. */
    var mapsOnline: Boolean
        get() = prefs.getBoolean(KEY_MAPS_ONLINE, false)
        set(value) = prefs.edit().putBoolean(KEY_MAPS_ONLINE, value).apply()

    /** Lets apps show permission prompts, for permissions Android will not let Keeper grant itself. */
    var setupPrompts: Boolean
        get() = prefs.getBoolean(KEY_SETUP_PROMPTS, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP_PROMPTS, value).apply()

    /** Testing only: keeps Wi-Fi usable (still firewalled per app). Needed on the F22, which has no T-Mobile data. */
    var allowWifi: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_WIFI, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_WIFI, value).apply()

    /** Lets a PC talk to the phone over USB again once debug mode is off, for updating Keeper. */
    var allowDebugging: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_DEBUGGING, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_DEBUGGING, value).apply()

    val lastApplyAt: Long get() = prefs.getLong(KEY_LAST_APPLY, 0L)
    val lastReason: String get() = prefs.getString(KEY_REASON, "") ?: ""

    fun saveReport(report: Report, reason: String) {
        prefs.edit()
            .putString(KEY_REPORT, report.toJson())
            .putString(KEY_REASON, reason)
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
        const val KEY_ALLOW_INSTALLS = "allow_installs"
        const val KEY_MAPS_ONLINE = "maps_online"
        const val KEY_SETUP_PROMPTS = "setup_prompts"
        const val KEY_ALLOW_WIFI = "allow_wifi"
        const val KEY_ALLOW_DEBUGGING = "allow_debugging"
        const val KEY_LAST_APPLY = "last_apply"
        const val KEY_REASON = "last_reason"
        const val KEY_REPORT = "report"
    }
}

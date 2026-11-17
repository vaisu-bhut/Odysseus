package com.rajadi.lockdown.state

import android.content.Context
import com.rajadi.lockdown.enforce.Report
import org.json.JSONObject

/**
 * A maintenance window: an Admin switch (PIN) that opens one thing for a short time and closes
 * by itself. [key] is also the name used in policy.json under maintenance.minutes.
 */
enum class Window(val key: String, val defaultMinutes: Int) {
    /** Lifts the install block, for adding the Notifications and Notes apps. */
    INSTALLS("installs", 15),

    /** Lets Google Maps reach the internet so it can download or refresh offline areas. */
    MAPS_ONLINE("mapsOnline", 60),

    /** Lets apps show permission prompts, for permissions Android will not let Keeper grant itself. */
    SETUP_PROMPTS("setupPrompts", 15),

    /** Lets a PC talk to the phone over USB again once debug mode is off, for updating Keeper. */
    USB_DEBUGGING("usbDebugging", 30),

    /** Lets a PC copy files to and from the phone over the cable (music, photos). */
    USB_TRANSFER("usbTransfer", 15),

    /** Opens Wi-Fi settings to join a new network, and lets its sign-in page through. */
    JOIN_WIFI("joinWifi", 10),

    /** Opens Bluetooth settings to pair a device. What is paired when it closes is the safe list. */
    PAIR_BLUETOOTH("pairBluetooth", 10),
}

/** One device on the Bluetooth safe list. */
data class SafeDevice(val address: String, val name: String)

/** Switches set from the Admin screen, plus the last report. */
class KeeperState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("keeper_state", Context.MODE_PRIVATE)

    /** True after "Lock this phone". Boot and package changes only re-apply the policy when locked. */
    var locked: Boolean
        get() = prefs.getBoolean(KEY_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCKED, value).apply()

    // ------------------------------------------------------------- windows

    /** Until when the window is open, in ms since 1970; 0 when closed. */
    fun openUntil(window: Window, now: Long = System.currentTimeMillis()): Long =
        prefs.getLong(KEY_WINDOW + window.key, 0L).takeIf { it > now } ?: 0L

    fun isOpen(window: Window, now: Long = System.currentTimeMillis()): Boolean = openUntil(window, now) > 0

    fun open(window: Window, minutes: Int, now: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_WINDOW + window.key, now + minutes * 60_000L).commit()
    }

    fun close(window: Window) {
        prefs.edit().remove(KEY_WINDOW + window.key).commit()
    }

    /**
     * The earliest time a window closes, including one whose time is already up but whose
     * closing pass has not run yet; 0 when there is none.
     */
    fun nextClosing(): Long =
        Window.entries.map { prefs.getLong(KEY_WINDOW + it.key, 0L) }.filter { it > 0 }.minOrNull() ?: 0L

    /** A window whose time is up but whose closing pass has not run yet. */
    fun hasLapsedWindow(now: Long = System.currentTimeMillis()): Boolean =
        Window.entries.any { prefs.getLong(KEY_WINDOW + it.key, 0L) in 1..now }

    /**
     * After a pass that started at [passStart]: forget the windows that were already closed when it
     * started (that pass closed them). One that ran out during the pass stays, so it gets its own pass.
     */
    fun forgetLapsedWindows(passStart: Long) {
        val edit = prefs.edit()
        Window.entries.forEach { if (prefs.getLong(KEY_WINDOW + it.key, 0L) in 1..passStart) edit.remove(KEY_WINDOW + it.key) }
        edit.commit()
    }

    val allowInstalls: Boolean get() = isOpen(Window.INSTALLS)
    val mapsOnline: Boolean get() = isOpen(Window.MAPS_ONLINE)
    val setupPrompts: Boolean get() = isOpen(Window.SETUP_PROMPTS)
    val allowDebugging: Boolean get() = isOpen(Window.USB_DEBUGGING)

    /** Testing only (debug mode): keeps Wi-Fi usable on a phone without mobile data, such as the F22. */
    var allowWifi: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_WIFI, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_WIFI, value).apply()

    // ----------------------------------------------------------- bluetooth

    /** Devices allowed to connect. Null until the list is first made (when the phone is locked). */
    var safeDevices: List<SafeDevice>?
        get() = prefs.getString(KEY_SAFE_DEVICES, null)?.let { text ->
            runCatching {
                val json = JSONObject(text)
                json.keys().asSequence().map { SafeDevice(it, json.optString(it, it)) }.sortedBy { it.name.lowercase() }.toList()
            }.getOrNull()
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_SAFE_DEVICES).commit()
            } else {
                val json = JSONObject()
                value.forEach { json.put(it.address, it.name) }
                prefs.edit().putString(KEY_SAFE_DEVICES, json.toString()).commit()
            }
        }

    /** Set while a pairing window is or was open; the safe list is taken from what is paired once it closes. */
    var safeListPending: Boolean
        get() = prefs.getBoolean(KEY_SAFE_PENDING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SAFE_PENDING, value).commit()
        }

    /** Why Bluetooth was switched off ("Speaker X tried to connect at 14:02"), or empty. */
    var bluetoothBlocked: String
        get() = prefs.getString(KEY_BT_BLOCKED, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_BT_BLOCKED, value).commit()
        }

    // -------------------------------------------------------------- report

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
        const val KEY_WINDOW = "window_until_"
        const val KEY_ALLOW_WIFI = "allow_wifi"
        const val KEY_SAFE_DEVICES = "bt_safe_devices"
        const val KEY_SAFE_PENDING = "bt_safe_pending"
        const val KEY_BT_BLOCKED = "bt_blocked"
        const val KEY_LAST_APPLY = "last_apply"
        const val KEY_REASON = "last_reason"
        const val KEY_REPORT = "report"
    }
}

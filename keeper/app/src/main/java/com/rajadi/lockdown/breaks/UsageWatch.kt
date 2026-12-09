package com.rajadi.lockdown.breaks

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import java.time.LocalDate
import java.time.ZoneId

/**
 * Reads Android's usage events: which app is in front, and how long each app was on screen today.
 * Needs usage access, which a device owner cannot give itself. It is given once from the PC:
 * adb shell appops set com.rajadi.lockdown GET_USAGE_STATS allow
 */
class UsageWatch(context: Context) {
    private val ctx = context.applicationContext
    private val usage = ctx.getSystemService(UsageStatsManager::class.java)
    private val power = ctx.getSystemService(PowerManager::class.java)
    private val keyguard = ctx.getSystemService(KeyguardManager::class.java)
    private val timeline = ForegroundTimeline()

    /** Where the next read starts, in ms since 1970; 0 before the first read. */
    private var readUntil = 0L

    /**
     * The app in front now, or null with the screen off or locked. Each call reads only the events
     * since the last one; the first reads the last six hours to find where things stand.
     */
    fun front(): String? {
        val now = System.currentTimeMillis()
        val from = if (readUntil == 0L || readUntil > now) now - SIX_HOURS else readUntil
        feed(usage.queryEvents(from, now) ?: return null, timeline)
        readUntil = now
        if (!power.isInteractive || keyguard.isKeyguardLocked) return null
        return timeline.front
    }

    companion object {
        private const val SIX_HOURS = 6 * 60 * 60 * 1000L

        fun hasAccess(context: Context): Boolean {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
            return appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
                AppOpsManager.MODE_ALLOWED
        }

        /** Minutes on screen today (since midnight) per app; empty without usage access. */
        fun minutesToday(context: Context): Map<String, Int> {
            if (!hasAccess(context)) return emptyMap()
            val usage = context.getSystemService(UsageStatsManager::class.java) ?: return emptyMap()
            val now = System.currentTimeMillis()
            val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val timeline = ForegroundTimeline()
            feed(usage.queryEvents(midnight, now) ?: return emptyMap(), timeline)
            return timeline.totals(now).mapValues { (it.value / 60_000L).toInt() }.filterValues { it > 0 }
        }

        private fun feed(events: UsageEvents, timeline: ForegroundTimeline) {
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> timeline.resumed(pkg, event.timeStamp)
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> timeline.left(pkg, event.timeStamp)
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN,
                    UsageEvents.Event.DEVICE_SHUTDOWN -> timeline.screenOff(event.timeStamp)
                }
            }
        }
    }
}

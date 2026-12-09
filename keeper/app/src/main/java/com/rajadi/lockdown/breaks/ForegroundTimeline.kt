package com.rajadi.lockdown.breaks

/**
 * Follows which app is in front from Android's usage events (screen opened, screen left, screen
 * off), and adds up each app's time on screen. No Android in it, so it can be tested on the PC.
 */
class ForegroundTimeline {
    /** The app in front, or null (screen off, locked, or nothing known yet). */
    var front: String? = null
        private set
    private var frontSince = 0L
    private val totals = HashMap<String, Long>()

    /** One of [pkg]'s screens came to the front at [time]. */
    fun resumed(pkg: String, time: Long) {
        close(time)
        front = pkg
        frontSince = time
    }

    /** One of [pkg]'s screens left the front. Another app's screen leaving changes nothing. */
    fun left(pkg: String, time: Long) {
        if (pkg != front) return
        close(time)
        front = null
    }

    /** The screen went off or the lock screen came up. */
    fun screenOff(time: Long) {
        close(time)
        front = null
    }

    /** Time on screen per app, counting the app still in front up to [now]. */
    fun totals(now: Long): Map<String, Long> {
        val result = HashMap(totals)
        front?.let { result[it] = (result[it] ?: 0L) + (now - frontSince).coerceAtLeast(0L) }
        return result
    }

    private fun close(time: Long) {
        val app = front ?: return
        totals[app] = (totals[app] ?: 0L) + (time - frontSince).coerceAtLeast(0L)
        frontSince = time
    }
}

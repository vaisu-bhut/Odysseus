package com.rajadi.lockdown.breaks

/**
 * The break rule on its own, with no Android in it, so it can be tested on the PC. Keeper calls
 * [tick] every few seconds while the screen is on, with the app in front. Times are milliseconds
 * on a clock that only moves forward (Android's elapsedRealtime), so changing the phone's clock
 * cannot shorten a break.
 *
 * - An app counts up while it stays on screen. After [useMs] it starts a break of [breakMs].
 * - During a break the app is cut off from the internet only while it is on screen. In the
 *   background it stays online, so its calls and messages still come in.
 * - The count starts over once the app has been away from the screen for [resetMs].
 * - A call (any app, or the phone) ends every break and pauses the count.
 */
class BreakRule(private val useMs: Long, private val breakMs: Long, private val resetMs: Long) {
    /** One app's clock. [breakUntil] is 0 when the app is not on a break. */
    data class Clock(var usedMs: Long = 0L, var lastSeen: Long = 0L, var breakUntil: Long = 0L)

    private val clocks = HashMap<String, Clock>()
    private var lastTick = 0L
    private var lastOnScreen: String? = null

    /**
     * One tick at [now]. [onScreen]: the app in front, or null when the screen is off or locked.
     * [inCall]: a call is ringing or going on. [tracked]: the apps that get breaks.
     * Returns the app whose internet must be cut right now, or null.
     */
    fun tick(now: Long, onScreen: String?, inCall: Boolean, tracked: Set<String>): String? {
        // Time since the last tick counts only if the same app was on screen then and now. A long
        // gap (the phone slept, Keeper restarted) never counts as use.
        val step = if (lastTick == 0L) 0L else (now - lastTick).coerceIn(0L, MAX_STEP)
        val stayed = onScreen != null && onScreen == lastOnScreen
        lastTick = now
        lastOnScreen = onScreen

        clocks.keys.retainAll(tracked)
        for (clock in clocks.values) {
            if (inCall || (clock.breakUntil != 0L && now >= clock.breakUntil)) {
                // A finished break (or a call) starts a fresh count.
                if (clock.breakUntil != 0L) clock.usedMs = 0L
                clock.breakUntil = 0L
            }
        }
        val app = onScreen?.takeIf { it in tracked }
        for ((pkg, clock) in clocks) {
            if (pkg != app && clock.breakUntil == 0L && now - clock.lastSeen >= resetMs) clock.usedMs = 0L
        }
        if (app == null) return null

        val clock = clocks.getOrPut(app) { Clock(lastSeen = now) }
        if (now - clock.lastSeen >= resetMs && clock.breakUntil == 0L) clock.usedMs = 0L
        clock.lastSeen = now
        if (inCall) return null
        if (clock.breakUntil != 0L) return app
        if (stayed) clock.usedMs += step
        if (clock.usedMs >= useMs) {
            clock.usedMs = 0L
            clock.breakUntil = now + breakMs
            return app
        }
        return null
    }

    /** When [pkg]'s break ends, on the same clock as [tick]; 0 when it is not on a break. */
    fun breakUntil(pkg: String): Long = clocks[pkg]?.breakUntil ?: 0L

    /** Every app on a break now, with when it ends. */
    fun onBreak(): Map<String, Long> = clocks.filterValues { it.breakUntil != 0L }.mapValues { it.value.breakUntil }

    /** How long [pkg] has been in use without a pause, in ms. */
    fun usedMs(pkg: String): Long = clocks[pkg]?.usedMs ?: 0L

    /** A copy of every clock, for saving. */
    fun snapshot(): Map<String, Clock> = clocks.mapValues { it.value.copy() }

    /** Puts saved clocks back (after Keeper restarted, on the same boot). */
    fun restore(saved: Map<String, Clock>) {
        clocks.clear()
        saved.forEach { (pkg, clock) -> clocks[pkg] = clock.copy() }
    }

    private companion object {
        /** The most one tick can add: a little over two tick intervals. */
        const val MAX_STEP = 15_000L
    }
}

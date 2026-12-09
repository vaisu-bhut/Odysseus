package com.rajadi.lockdown

import com.rajadi.lockdown.breaks.BreakRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BreakRuleTest {
    private val min = 60_000L
    private val brave = "com.brave.browser"
    private val gmail = "com.google.android.gm"
    private val tracked = setOf(brave, gmail)

    /** Ticks every 5 seconds from [from] to [to] with [app] on screen; returns the last answer and the time. */
    private fun BreakRule.run(from: Long, to: Long, app: String?, inCall: Boolean = false): Pair<String?, Long> {
        var t = from
        var last: String? = null
        while (t <= to) {
            last = tick(t, app, inCall, tracked)
            t += 5_000L
        }
        return last to (t - 5_000L)
    }

    private fun rule() = BreakRule(useMs = 25 * min, breakMs = 5 * min, resetMs = 5 * min)

    @Test
    fun breakStartsAfter25MinutesOnScreen() {
        val r = rule()
        val (before, t1) = r.run(1_000L, 1_000L + 24 * min, brave)
        assertNull(before)
        val (after, t2) = r.run(t1 + 5_000L, t1 + 2 * min, brave)
        assertEquals(brave, after)
        assertEquals(true, r.breakUntil(brave) > t2)
    }

    @Test
    fun breakCutsOnlyWhileOnScreenAndEndsAfter5Minutes() {
        val r = rule()
        val (_, t1) = r.run(1_000L, 1_000L + 26 * min, brave)
        assertEquals(brave, r.tick(t1 + 5_000L, brave, false, tracked))
        // In the background (home screen) the app is online again.
        assertNull(r.tick(t1 + 10_000L, "com.rajadi.lockdown", false, tracked))
        // Back on screen during the break: cut again.
        assertEquals(brave, r.tick(t1 + 15_000L, brave, false, tracked))
        // After the break: online, and the count starts from zero.
        val end = r.breakUntil(brave)
        assertNull(r.tick(end + 1_000L, brave, false, tracked))
        assertEquals(0L, r.breakUntil(brave))
        assertEquals(true, r.usedMs(brave) < min)
    }

    @Test
    fun fiveMinutesAwayStartsTheCountOver() {
        val r = rule()
        val (_, t1) = r.run(1_000L, 1_000L + 20 * min, brave)
        r.run(t1 + 5_000L, t1 + 6 * min, null) // screen off for 6 minutes
        val (answer, _) = r.run(t1 + 6 * min + 5_000L, t1 + 6 * min + 10 * min, brave)
        assertNull(answer) // 10 more minutes is far from 25: the count restarted
        assertEquals(true, r.usedMs(brave) in 9 * min..11 * min)
    }

    @Test
    fun aShortLookAwayKeepsTheCount() {
        val r = rule()
        val (_, t1) = r.run(1_000L, 1_000L + 20 * min, brave)
        r.run(t1 + 5_000L, t1 + 2 * min, gmail) // two minutes in Gmail
        val (answer, _) = r.run(t1 + 2 * min + 5_000L, t1 + 2 * min + 6 * min, brave)
        assertEquals(brave, answer) // 20 + 6 minutes in Brave: break
    }

    @Test
    fun aCallEndsBreaksAndPausesTheCount() {
        val r = rule()
        val (_, t1) = r.run(1_000L, 1_000L + 26 * min, brave)
        assertEquals(true, r.breakUntil(brave) > 0)
        // A call: every break ends, nothing is cut, nothing counts.
        val (during, t2) = r.run(t1 + 5_000L, t1 + 40 * min, brave, inCall = true)
        assertNull(during)
        assertEquals(0L, r.breakUntil(brave))
        assertEquals(0L, r.usedMs(brave))
        // After the call the app counts again from where it was (zero, the break had reset it).
        r.run(t2 + 5_000L, t2 + 10 * min, brave)
        assertEquals(true, r.usedMs(brave) in 9 * min..11 * min)
    }

    @Test
    fun appsWithoutBreaksAreNeverCut() {
        val r = rule()
        val (answer, _) = r.run(1_000L, 1_000L + 60 * min, "com.android.vending")
        assertNull(answer)
    }

    @Test
    fun aLongGapBetweenTicksIsNotCountedAsUse() {
        val r = rule()
        r.tick(1_000L, brave, false, tracked)
        // Keeper was asleep for an hour with Brave last on screen: at most one step counts.
        r.tick(1_000L + 60 * min, brave, false, tracked)
        assertEquals(true, r.usedMs(brave) <= 15_000L)
    }

    @Test
    fun savedClocksComeBack() {
        val r = rule()
        r.run(1_000L, 1_000L + 10 * min, brave)
        val copy = rule()
        copy.restore(r.snapshot())
        assertEquals(r.usedMs(brave), copy.usedMs(brave))
    }
}

package com.rajadi.lockdown

import com.rajadi.lockdown.breaks.ForegroundTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundTimelineTest {
    @Test
    fun followsTheAppInFrontAndAddsUpTime() {
        val t = ForegroundTimeline()
        t.resumed("a", 0)
        t.left("a", 60_000)
        t.resumed("b", 60_000)
        // "a" leaving again changes nothing: "b" is in front.
        t.left("a", 70_000)
        assertEquals("b", t.front)
        t.screenOff(120_000)
        assertNull(t.front)
        val totals = t.totals(500_000)
        assertEquals(60_000L, totals["a"])
        assertEquals(60_000L, totals["b"])
    }

    @Test
    fun theNextAppCanOpenBeforeTheLastOneLeaves() {
        val t = ForegroundTimeline()
        t.resumed("a", 0)
        t.resumed("b", 10_000)
        t.left("a", 10_500)
        assertEquals("b", t.front)
        assertEquals(10_000L, t.totals(10_000)["a"])
    }

    @Test
    fun theAppStillInFrontCountsUpToNow() {
        val t = ForegroundTimeline()
        t.resumed("a", 1_000)
        assertEquals(9_000L, t.totals(10_000)["a"])
    }
}

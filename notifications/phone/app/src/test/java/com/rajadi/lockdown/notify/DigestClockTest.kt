package com.rajadi.lockdown.notify

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DigestClockTest {
    private val zone = TimeZone.getTimeZone("America/New_York")
    private val hours = listOf(12, 18)

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance(zone).apply {
            clear()
            set(2026, Calendar.NOVEMBER, day, hour, minute, 0)
        }.timeInMillis

    @Test
    fun morningBelongsToYesterdayEvening() {
        assertEquals(at(15, 18), DigestClock.lastSlot(at(16, 9, 30), hours, zone))
    }

    @Test
    fun afternoonBelongsToNoon() {
        assertEquals(at(16, 12), DigestClock.lastSlot(at(16, 15, 45), hours, zone))
    }

    @Test
    fun eveningBelongsToSixOClock() {
        assertEquals(at(16, 18), DigestClock.lastSlot(at(16, 20, 53), hours, zone))
    }

    @Test
    fun exactlyOnTheHourCounts() {
        assertEquals(at(16, 12), DigestClock.lastSlot(at(16, 12, 0), hours, zone))
    }

    @Test
    fun justAfterMidnightStillYesterdayEvening() {
        assertEquals(at(15, 18), DigestClock.lastSlot(at(16, 0, 5), hours, zone))
    }

    @Test
    fun daylightSavingChangeDayStillWorks() {
        // 1 Nov 2026 is the day clocks go back in New York.
        assertEquals(at(1, 12), DigestClock.lastSlot(at(1, 14, 0), hours, zone))
    }
}

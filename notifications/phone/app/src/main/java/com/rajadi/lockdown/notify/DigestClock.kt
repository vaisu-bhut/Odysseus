package com.rajadi.lockdown.notify

import java.util.Calendar
import java.util.TimeZone

/** When the digest is due. Plain Kotlin, so it is unit-tested without a phone. */
object DigestClock {
    /** The most recent digest time (one of [hours], on the hour) at or before [now]; 0 if none in the last two days. */
    fun lastSlot(now: Long, hours: List<Int>, zone: TimeZone): Long =
        candidates(now, hours, zone, -1..0).filter { it <= now }.maxOrNull() ?: 0L

    /** The next digest time strictly after [now], so the digest can be booked for it. A day ahead if [hours] is empty. */
    fun nextSlot(now: Long, hours: List<Int>, zone: TimeZone): Long =
        candidates(now, hours, zone, 0..1).filter { it > now }.minOrNull() ?: (now + 86_400_000L)

    /** Each of [hours] on each day in [days] (0 is today), as wall-clock times in [zone]. */
    private fun candidates(now: Long, hours: List<Int>, zone: TimeZone, days: IntRange): List<Long> =
        days.flatMap { day ->
            hours.map { hour ->
                Calendar.getInstance(zone).apply {
                    timeInMillis = now
                    add(Calendar.DAY_OF_YEAR, day)
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
        }
}

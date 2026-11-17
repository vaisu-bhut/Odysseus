package com.rajadi.lockdown.notify

import java.util.Calendar
import java.util.TimeZone

/** When the digest is due. Plain Kotlin, so it is unit-tested without a phone. */
object DigestClock {
    /** The most recent digest time (one of [hours], on the hour) at or before [now]; 0 if none in the last two days. */
    fun lastSlot(now: Long, hours: List<Int>, zone: TimeZone): Long {
        val candidates = (0..1).flatMap { daysBack ->
            hours.map { hour ->
                Calendar.getInstance(zone).apply {
                    timeInMillis = now
                    add(Calendar.DAY_OF_YEAR, -daysBack)
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
        }
        return candidates.filter { it <= now }.maxOrNull() ?: 0L
    }
}

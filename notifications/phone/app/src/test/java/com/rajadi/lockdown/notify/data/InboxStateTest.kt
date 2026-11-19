package com.rajadi.lockdown.notify.data

import com.rajadi.lockdown.notify.Shade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxStateTest {
    private fun key(n: Int) = n.toString().padStart(13, '0') + "_message$n"

    private fun incoming(n: Int, priority: String = "now") =
        InMessage(key(n), "message$n", "slack", "chat", "Sender $n", "text", n.toLong(), n.toLong(), priority, true)

    private val ready = InboxState(fetchedOnce = true)

    @Test
    fun firstCheckStaysSilentUntilItReachesTheEnd() {
        val first = InboxState().merge(listOf(incoming(1)), key(1), complete = false, announce = true, now = 100)
        assertTrue(first.announced.isEmpty())
        assertFalse(first.state.fetchedOnce)
        assertTrue(first.state.messages.single().let { it.notified && it.cleared })

        val second = first.state.merge(listOf(incoming(2)), key(2), complete = true, announce = true, now = 200)
        assertTrue(second.announced.isEmpty())
        assertTrue(second.state.fetchedOnce)
        assertEquals(200L, second.state.lastDigestAt)

        val third = second.state.merge(listOf(incoming(3)), key(3), complete = true, announce = true, now = 300)
        assertEquals(listOf(key(3)), third.announced.map { it.key })
        assertTrue(third.state.messages.first { it.key == key(3) }.notified)
    }

    @Test
    fun nothingIsMarkedWhileNotificationsAreOff() {
        val off = ready.merge(listOf(incoming(1)), key(1), complete = true, announce = false, now = 1)
        assertTrue(off.announced.isEmpty())
        assertFalse(off.state.messages.single().notified)
        // Back on: announced with the next check, even when nothing new came.
        val on = off.state.merge(emptyList(), key(1), complete = true, announce = true, now = 2)
        assertEquals(listOf(key(1)), on.announced.map { it.key })
        assertTrue(on.state.messages.single().notified)
    }

    @Test
    fun aMessageIsAddedAndAnnouncedOnce() {
        val once = ready.merge(listOf(incoming(1)), key(1), complete = true, announce = true, now = 1)
        val twice = once.state.merge(listOf(incoming(1)), key(1), complete = true, announce = true, now = 2)
        assertEquals(1, twice.state.messages.size)
        assertTrue(twice.announced.isEmpty())
    }

    @Test
    fun readingPositionNeverGoesBack() {
        val s = ready.copy(cursor = key(5)).merge(emptyList(), key(3), complete = true, announce = true, now = 1).state
        assertEquals(key(5), s.cursor)
    }

    @Test
    fun digestCountsEverythingStillWaiting() {
        val noon = ready.copy(messages = listOf(incoming(1, "later"))).takeDigest(slot = 1_000, now = 1_001)!!
        assertTrue(noon.messages.single().notified)
        // The same slot is taken once.
        assertNull(noon.takeDigest(slot = 1_000, now = 1_500))
        // At 18:00 the unread one from 12:00 still counts, beside the new one.
        val evening = noon.copy(messages = listOf(incoming(2, "later")) + noon.messages).takeDigest(slot = 2_000, now = 2_001)!!
        assertEquals(2, Shade.plan(evening.messages, emptySet(), emptySet()).digest.size)
    }

    @Test
    fun openingTheInboxClearsEverything() {
        val cleared = ready.copy(messages = listOf(incoming(1), incoming(2, "later"))).clearShade()
        assertTrue(cleared.messages.all { it.cleared })
        val digest = cleared.takeDigest(slot = 1_000, now = 1_001)!!
        val plan = Shade.plan(digest.messages, emptySet(), emptySet())
        assertTrue(plan.digest.isEmpty() && plan.more.isEmpty() && plan.show.isEmpty())
    }

    @Test
    fun readMessagesStayRead() {
        val s = ready.copy(messages = listOf(incoming(1))).markSeen(key(1))
        assertTrue(s.messages.single().seen)
        assertEquals(s, s.markSeen(key(1)))
    }
}

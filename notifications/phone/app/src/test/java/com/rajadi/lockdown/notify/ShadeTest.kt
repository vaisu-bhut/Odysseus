package com.rajadi.lockdown.notify

import com.rajadi.lockdown.notify.data.InMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShadeTest {
    private fun key(n: Int) = n.toString().padStart(13, '0') + "_message$n"

    private fun message(n: Int, priority: String = "now", seen: Boolean = false, notified: Boolean = true, cleared: Boolean = false) =
        InMessage(key(n), "message$n", "slack", "chat", "Sender $n", "text", n.toLong(), n.toLong(), priority, true,
            seen = seen, notified = notified, cleared = cleared)

    private fun keys(messages: List<InMessage>) = messages.map { it.key }

    @Test
    fun atMostThreeOfTheNewestShowOnTheirOwn() {
        val messages = (1..5).map { message(it) }
        val plan = Shade.plan(messages, showing = emptySet(), alert = keys(messages).toSet())
        assertEquals(listOf(key(5), key(4), key(3)), keys(plan.show))
        assertEquals(plan.show, plan.post)
        assertEquals(listOf(key(2), key(1)), keys(plan.more))
    }

    @Test
    fun newerOnesPushOlderOnesIntoTheSummary() {
        val messages = (1..4).map { message(it) }
        val plan = Shade.plan(messages, showing = setOf(key(1), key(2), key(3)), alert = setOf(key(4)))
        assertEquals(listOf(key(4)), keys(plan.post))
        assertEquals(setOf(key(1)), plan.cancel)
        assertEquals(listOf(key(1)), keys(plan.more))
    }

    @Test
    fun aSwipedAwayMessageDoesNotComeBack() {
        // Message 1 was swiped away: no longer showing, and nothing new was announced.
        val plan = Shade.plan(listOf(message(1), message(2)), showing = setOf(key(2)), alert = emptySet())
        assertTrue(plan.post.isEmpty())
        assertEquals(listOf(key(2)), keys(plan.show))
        assertEquals(listOf(key(1)), keys(plan.more))
    }

    @Test
    fun readAndClearedOnesGo() {
        val messages = listOf(message(1, seen = true), message(2, cleared = true), message(3))
        val plan = Shade.plan(messages, showing = setOf(key(1), key(2), key(3)), alert = emptySet())
        assertEquals(setOf(key(1), key(2)), plan.cancel)
        assertEquals(listOf(key(3)), keys(plan.show))
        assertTrue(plan.more.isEmpty())
    }

    @Test
    fun digestCountsUnreadOnesItTook() {
        val messages = listOf(
            message(1, "later"),
            message(2, "later", seen = true),
            message(3, "later", cleared = true),
            message(4, "later", notified = false),
        )
        assertEquals(listOf(key(1)), keys(Shade.plan(messages, emptySet(), emptySet()).digest))
    }
}

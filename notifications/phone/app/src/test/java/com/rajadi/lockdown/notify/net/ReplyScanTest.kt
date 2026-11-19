package com.rajadi.lockdown.notify.net

import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.OutMessage
import com.rajadi.lockdown.notify.data.Status
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyScanTest {
    private fun waiting(id: String, ms: Long) =
        OutMessage(id, "text", 1, Status.SENT, key = "${ms}_$id", kind = Kind.REPLY, remoteStatus = "pending")

    private fun page(vararg replies: ReplyScan.Reply, cursor: String, more: Boolean) = ReplyScan.Page(replies.toList(), cursor, more)

    @Test
    fun startsJustBeforeTheOldestWaitingReply() {
        val start = ReplyScan.startAfter(listOf(waiting("b", 1_700_000_005_000), waiting("a", 1_700_000_001_000)))
        assertEquals("1700000000999", start)
    }

    @Test
    fun withoutAKeyStartsAnHourBeforeItWasSent() {
        val m = OutMessage("a", "text", 1, Status.SENT, sentAt = 1_700_003_600_000L, kind = Kind.REPLY)
        assertEquals("1699999999999", ReplyScan.startAfter(listOf(m)))
    }

    @Test
    fun stopsOnceEveryWaitingReplyIsFound() {
        val asked = mutableListOf<String>()
        val found = ReplyScan.collect(setOf("a", "b"), "1") { after ->
            asked += after
            when (after) {
                "1" -> page(ReplyScan.Reply("a", "sent", null), cursor = "2", more = true)
                "2" -> page(ReplyScan.Reply("x", "sent", null), ReplyScan.Reply("b", "failed", "no"), cursor = "3", more = true)
                else -> throw AssertionError("read past the last waiting reply")
            }
        }
        assertEquals(listOf("1", "2"), asked)
        assertEquals(mapOf("a" to ("sent" to null), "b" to ("failed" to "no")), found)
    }

    @Test
    fun stopsAtTheEndOfTheReplies() {
        var pages = 0
        val found = ReplyScan.collect(setOf("a", "b"), "") {
            pages++
            page(ReplyScan.Reply("a", "pending", null), cursor = "9", more = false)
        }
        assertEquals(1, pages)
        assertEquals(mapOf("a" to ("pending" to null)), found)
    }

    @Test
    fun readsAtMostTheLimitPerCheck() {
        var pages = 0
        ReplyScan.collect(setOf("a"), "") {
            pages++
            page(cursor = pages.toString(), more = true)
        }
        assertEquals(ReplyScan.MAX_PAGES, pages)
    }
}

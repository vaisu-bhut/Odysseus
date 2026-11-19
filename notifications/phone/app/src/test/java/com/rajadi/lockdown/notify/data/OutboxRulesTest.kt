package com.rajadi.lockdown.notify.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxRulesTest {
    private val day = 86_400_000L

    private fun note(id: String, status: Status = Status.QUEUED) = OutMessage(id, "text", 1, status)

    private fun reply(id: String, status: Status, remote: String? = null, key: String? = null) =
        OutMessage(id, "text", 1, status, key = key, kind = Kind.REPLY, replyTo = "0000000000001_message1", remoteStatus = remote)

    @Test
    fun claimTakesTheOldestUnsentOne() {
        val (next, claimed) = OutboxRules.claimNext(listOf(note("a", Status.SENT), note("b"), note("c")))!!
        assertEquals("b", claimed.id)
        assertEquals(Status.SENDING, claimed.status)
        assertEquals(1, claimed.attempts)
        assertEquals(claimed, next[1])
        assertNull(OutboxRules.claimNext(listOf(note("a", Status.SENT))))
    }

    @Test
    fun aReplacedPassCannotWriteOverTheNewOne() {
        // The old pass claimed attempt 1, was replaced, and the new pass claimed attempt 2.
        val (afterOld, old) = OutboxRules.claimNext(listOf(note("a")))!!
        val (afterNew, new) = OutboxRules.claimNext(afterOld)!!
        // The old pass's late result is not written while the new one owns the message...
        assertNull(OutboxRules.settle(afterNew, "a", old.attempts) { it.copy(status = Status.QUEUED) })
        val sent = OutboxRules.settle(afterNew, "a", new.attempts) { it.copy(status = Status.SENT) }!!
        assertEquals(Status.SENT, sent.single().status)
        // ...nor after it reached the PC: it never goes back to "Waiting for signal".
        assertNull(OutboxRules.settle(sent, "a", old.attempts) { it.copy(status = Status.QUEUED, error = "Waiting for signal") })
    }

    @Test
    fun aNewAddressClosesOutReplies() {
        val list = listOf(note("n"), reply("q", Status.QUEUED), reply("w", Status.SENT, "pending"), reply("d", Status.SENT, "sent"))
        val closed = OutboxRules.closeOutReplies(list)
        // Notes go to whichever inbox is set up.
        assertEquals(Status.QUEUED, closed[0].status)
        assertEquals(Status.FAILED, closed[1].status)
        assertEquals("the inbox address changed", closed[1].error)
        assertEquals(Outbox.UNKNOWN_RESULT, closed[2].remoteStatus)
        assertEquals("sent", closed[3].remoteStatus)
        assertTrue(closed.none(OutboxRules::awaitingResult))
    }

    @Test
    fun aClosedReplyStaysClosed() {
        val closed = listOf(reply("w", Status.SENT, Outbox.UNKNOWN_RESULT))
        assertEquals(closed, OutboxRules.applyReplyResults(closed, mapOf("w" to ("pending" to null))))
        val waiting = listOf(reply("w", Status.SENT, "pending"))
        assertEquals("sent", OutboxRules.applyReplyResults(waiting, mapOf("w" to ("sent" to null))).single().remoteStatus)
    }

    @Test
    fun waitingStopsAfterTheInboxsThirtyDays() {
        val at = 1_700_000_000_000L
        val list = listOf(reply("w", Status.SENT, "pending", key = "${at}_reply0001"))
        assertEquals("pending", OutboxRules.giveUp(list, at + 29 * day).single().remoteStatus)
        assertEquals(Outbox.UNKNOWN_RESULT, OutboxRules.giveUp(list, at + 31 * day).single().remoteStatus)
    }
}

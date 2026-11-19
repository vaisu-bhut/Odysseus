package com.rajadi.lockdown.notes

import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NoteLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteLogicTest {
    private fun note(
        id: String = "n1",
        text: String = "",
        kind: NoteKind = NoteKind.TEXT,
        updatedAt: Long = 1,
        version: Int = 1,
        synced: Int = 0,
        deleted: Boolean = false,
        error: String? = null,
    ) = Note(id, kind, text, 1, updatedAt, version, deleted, durationMs = 42_000, syncedVersion = synced, syncError = error)

    @Test fun titleIsTheFirstLineWithText() {
        assertEquals("Groceries", NoteLogic.title(note(text = "\n  Groceries  \nmilk\nbread")))
        assertEquals("Voice note", NoteLogic.title(note(kind = NoteKind.VOICE)))
        assertEquals("Empty note", NoteLogic.title(note(text = "   ")))
        val long = NoteLogic.title(note(text = "x".repeat(200)))
        assertEquals(NoteLogic.MAX_TITLE, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun previewIsTheRestOnOneLine() {
        assertEquals("milk bread", NoteLogic.preview(note(text = "Groceries\nmilk\n\nbread")))
        assertEquals("", NoteLogic.preview(note(text = "Only a title")))
    }

    @Test fun searchNeedsEveryWordAnywhereAnyCase() {
        val n = note(text = "Call the Dentist\nabout Thursday")
        assertTrue(NoteLogic.matches(n, "dentist thursday"))
        assertTrue(NoteLogic.matches(n, "  "))
        assertFalse(NoteLogic.matches(n, "dentist friday"))
        assertTrue(NoteLogic.matches(note(kind = NoteKind.VOICE), "voice"))
    }

    @Test fun listShowsLiveNotesNewestFirst() {
        val list = listOf(note("a", "a", updatedAt = 1), note("b", "b", updatedAt = 3), note("c", "c", updatedAt = 2, deleted = true))
        assertEquals(listOf("b", "a"), NoteLogic.visible(list).map { it.id })
    }

    @Test fun syncGoesOldestFirstAndSkipsRefusedNotes() {
        val list = listOf(
            note("done", updatedAt = 1, version = 2, synced = 2),
            note("refused", updatedAt = 2, error = "Too large"),
            note("old", updatedAt = 3),
            note("new", updatedAt = 4),
        )
        assertEquals("old", NoteLogic.nextToSync(list)?.id)
        assertEquals(2, NoteLogic.waiting(list))
        assertEquals(1, NoteLogic.refused(list))
        assertNull(NoteLogic.nextToSync(listOf(note(version = 3, synced = 3))))
    }

    @Test fun durations() {
        assertEquals("0:07", NoteLogic.duration(7_400))
        assertEquals("3:45", NoteLogic.duration(225_000))
        assertEquals("61:02", NoteLogic.duration(3_662_000))
    }

    @Test fun restoringNeverOverwritesUnsentChanges() {
        val server = note(text = "from server", version = 5, synced = 5)
        // Nothing on the phone: take it (but not a deleted one).
        assertEquals("from server", NoteLogic.mergeFromServer(null, server)?.text)
        assertNull(NoteLogic.mergeFromServer(null, server.copy(deleted = true)))
        // An edit on the phone not yet sent wins.
        val editing = note(text = "mine", version = 6, synced = 5)
        assertEquals("mine", NoteLogic.mergeFromServer(editing, server)?.text)
        // An older, fully synced copy is replaced; a newer deletion removes it.
        val older = note(text = "old", version = 3, synced = 3)
        assertEquals("from server", NoteLogic.mergeFromServer(older, server)?.text)
        assertNull(NoteLogic.mergeFromServer(older, server.copy(deleted = true)))
    }

    @Test fun aNoteToldToWaitDoesNotHoldUpTheRest() {
        val list = listOf(note("stuck", updatedAt = 1), note("next", updatedAt = 2))
        assertEquals("next", NoteLogic.nextToSync(list, skip = setOf("stuck"))?.id)
        assertNull(NoteLogic.nextToSync(list, skip = setOf("stuck", "next")))
        // Skipped for this run only: still counted as waiting.
        assertEquals(2, NoteLogic.waiting(list))
    }

    @Test fun deletingDropsOnlyWhatTheServerNeverGot() {
        // Never handed to the server: simply gone.
        assertNull(NoteLogic.deleted(note(), now = 9))
        // Sent but not confirmed (still in flight, or the answer was lost): the server may have it.
        val inFlight = NoteLogic.deleted(note(text = "x", version = 2).copy(sent = true), now = 9)!!
        assertTrue(inFlight.deleted)
        assertEquals(3, inFlight.version)
        assertEquals("", inFlight.text)
        assertEquals(9L, inFlight.updatedAt)
        assertFalse(inFlight.synced)
        // A recording handed to the uploader, or a confirmed version, counts too.
        assertTrue(NoteLogic.deleted(note(kind = NoteKind.VOICE).copy(audioUploaded = true), now = 9)!!.deleted)
        assertTrue(NoteLogic.deleted(note(synced = 1), now = 9)!!.deleted)
    }

    @Test fun aNoteGoneAfterItWasSentGetsATombstone() {
        val tombstone = NoteLogic.tombstone(note(text = "x", version = 2), now = 5)
        assertTrue(tombstone.deleted)
        assertTrue(tombstone.sent)
        assertEquals(3, tombstone.version)
        // Sent at the next sync like any other change.
        assertEquals(tombstone, NoteLogic.nextToSync(listOf(tombstone)))
    }

    @Test fun aRefusalStaysWithTheVersionItWasFor() {
        // Version 2 was refused, but the note is at 3 now: the newer edit gets its own try.
        val edited = listOf(note(version = 3))
        assertNull(NoteLogic.withError(edited, "n1", 2, "Too large").single().syncError)
        assertEquals("Too large", NoteLogic.withError(edited, "n1", 3, "Too large").single().syncError)
    }

    @Test fun twoNotesWithOneIdKeepTheNewest() {
        val list = listOf(note("a", "old", version = 1), note("b", "b"), note("a", "new", version = 4), note("a", "mid", version = 2))
        val unique = NoteLogic.withoutDuplicates(list)
        assertEquals(listOf("a", "b"), unique.map { it.id })
        assertEquals("new", unique.first().text)
    }

    @Test fun aNewAddressGetsEveryLiveNoteAgain() {
        val voice = note("voice", kind = NoteKind.VOICE, version = 2, synced = 2).copy(audioUploaded = true, sent = true)
        val deletion = note("gone", version = 3, synced = 2, deleted = true)
        val reset = NoteLogic.forNewServer(listOf(voice, deletion))
        val again = reset.first { it.id == "voice" }
        assertEquals(0, again.syncedVersion)
        assertFalse(again.audioUploaded)
        // Still counts as sent: the new address may be the same service, so a delete must reach it.
        assertTrue(again.sent)
        // A deletion still waiting goes as it is.
        assertEquals(deletion, reset.first { it.id == "gone" })
        assertEquals(2, NoteLogic.waiting(reset))
    }

    @Test fun aNewerVersionOnTheServerTheLatestChangeWins() {
        val server = note(text = "server", updatedAt = 50, version = 7, synced = 7).copy(sent = true)
        // Changed on the phone after the server's copy: it goes above it and is sent again.
        val bumped = NoteLogic.overServer(note(text = "mine", updatedAt = 60, version = 3, synced = 2), server)!!
        assertEquals("mine", bumped.text)
        assertEquals(8, bumped.version)
        assertFalse(bumped.synced)
        // Nothing on the phone newer than the server's copy: the phone takes that copy.
        val older = note(text = "older", updatedAt = 40, version = 3)
        val taken = NoteLogic.overServer(older, server)!!
        assertEquals("server", taken.text)
        assertTrue(taken.synced)
        // And a deletion there removes it here.
        assertNull(NoteLogic.overServer(older, server.copy(deleted = true, text = "")))
        // Edited past the server's version meanwhile: left as it is, that version goes next.
        val ahead = note(text = "ahead", updatedAt = 30, version = 9)
        assertEquals(ahead, NoteLogic.overServer(ahead, server))
    }
}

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
}

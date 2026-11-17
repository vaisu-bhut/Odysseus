package com.rajadi.lockdown.notes.data

import java.util.Locale

/** What a note is: written text, or a voice recording with an optional caption. */
enum class NoteKind { TEXT, VOICE }

/**
 * One note as the phone keeps it. [version] goes up with every change made on this phone (the only
 * place notes are edited); the server keeps whichever version is highest, so a retry or a late
 * arrival can never undo an edit. [syncedVersion] is the version the server has confirmed.
 */
data class Note(
    val id: String,
    val kind: NoteKind,
    /** The note itself, or a voice note's caption. */
    val text: String,
    val createdAt: Long,
    val updatedAt: Long,
    val version: Int,
    val deleted: Boolean = false,
    val durationMs: Long = 0,
    val syncedVersion: Int = 0,
    /** Voice notes: the recording has reached the server's storage. */
    val audioUploaded: Boolean = false,
    /** Why the server refused this version; cleared by the next change or by Retry. */
    val syncError: String? = null,
) {
    val synced: Boolean get() = syncedVersion >= version
}

/** The parts with no Android in them, so they are unit tested. */
object NoteLogic {
    const val MAX_TEXT = 20000
    const val MAX_TITLE = 80

    /** The first line that has something on it. */
    fun title(note: Note): String {
        val line = note.text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        return when {
            line != null -> if (line.length > MAX_TITLE) line.take(MAX_TITLE - 1).trimEnd() + "…" else line
            note.kind == NoteKind.VOICE -> "Voice note"
            else -> "Empty note"
        }
    }

    /** What comes after the title, on one line, for the list. */
    fun preview(note: Note, max: Int = 140): String {
        val lines = note.text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val rest = lines.drop(1).joinToString(" ")
        return if (rest.length > max) rest.take(max - 1).trimEnd() + "…" else rest
    }

    /** Case-insensitive search in the whole text; every word of the query must appear. */
    fun matches(note: Note, query: String): Boolean {
        val words = query.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val text = note.text.lowercase(Locale.ROOT) + if (note.kind == NoteKind.VOICE) " voice" else ""
        return words.all { it in text }
    }

    /** The list as shown: not deleted, last changed first. */
    fun visible(all: List<Note>, query: String = ""): List<Note> =
        all.filter { !it.deleted && matches(it, query) }.sortedByDescending { it.updatedAt }

    /** The next note to send: the oldest change not yet on the server, skipping refused ones. */
    fun nextToSync(all: List<Note>): Note? =
        all.filter { !it.synced && it.syncError == null }.minByOrNull { it.updatedAt }

    fun waiting(all: List<Note>): Int = all.count { !it.synced && it.syncError == null }

    fun refused(all: List<Note>): Int = all.count { !it.synced && it.syncError != null }

    /** 0:07, 3:45, 61:02. */
    fun duration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    /**
     * Restoring from the server onto this phone: the server's version replaces the phone's only when
     * it is newer and the phone has nothing of its own waiting to be sent for that note.
     */
    fun mergeFromServer(local: Note?, server: Note): Note? = when {
        local == null -> if (server.deleted) null else server
        !local.synced -> local
        server.version > local.version -> if (server.deleted) null else server
        else -> local
    }
}

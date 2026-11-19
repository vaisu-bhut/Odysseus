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
    /**
     * Some version, or the recording, was handed to the server, answered or not. The server may
     * have the note from then on, so deleting it has to tell the server too.
     */
    val sent: Boolean = false,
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

    /**
     * The next note to send: the oldest change not yet on the server, skipping refused ones and
     * [skip] (told to try later in this run, so one stuck note does not hold up the rest).
     */
    fun nextToSync(all: List<Note>, skip: Set<String> = emptySet()): Note? =
        all.filter { !it.synced && it.syncError == null && it.id !in skip }.minByOrNull { it.updatedAt }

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

    /**
     * Deleting [note]. Null when nothing of it was ever handed to the server, so it can simply go.
     * Otherwise a tombstone: the server may have it even without having answered (the request in
     * flight, or the answer lost), so the next sync deletes it there, on the PC and in its storage.
     */
    fun deleted(note: Note, now: Long): Note? =
        if (!note.sent && note.syncedVersion == 0 && !note.audioUploaded) null else tombstone(note, now)

    /** A deletion of [note] still to be sent, one version above it. */
    fun tombstone(note: Note, now: Long): Note =
        note.copy(deleted = true, text = "", updatedAt = now, version = note.version + 1, sent = true, syncError = null)

    /** A refusal belongs to the version that was sent: a newer edit since then gets its own try. */
    fun withError(all: List<Note>, id: String, version: Int, error: String): List<Note> =
        all.map { if (it.id == id && it.version == version) it.copy(syncError = error) else it }

    /** Older builds could keep two notes with one id, which breaks the list: the newest version of each stays. */
    fun withoutDuplicates(all: List<Note>): List<Note> =
        all.groupBy { it.id }.values.map { same -> same.maxBy { it.version } }

    /**
     * A new notes address: that service may have none of these notes, so every live note is sent
     * again, recording first. Deletions still waiting go as they are, and [Note.sent] stays: the new
     * address may be the same service, and a delete must still reach it.
     */
    fun forNewServer(all: List<Note>): List<Note> =
        all.map { if (it.deleted) it else it.copy(syncedVersion = 0, audioUploaded = false) }

    /**
     * The server kept a newer version ([server]) than the one the phone sent, so the phone's was
     * ignored. The latest change wins: when the phone's note was changed after the server's copy,
     * it goes above the server's version and is sent again; when nothing on the phone is newer, the
     * phone takes the server's copy (null: the server has it deleted).
     */
    fun overServer(local: Note, server: Note): Note? = when {
        // Edited again since then: that version goes next and wins anyway.
        local.version > server.version -> local
        local.updatedAt > server.updatedAt -> local.copy(version = server.version + 1, syncError = null)
        server.deleted -> null
        else -> server.copy(sent = true, syncedVersion = server.version)
    }
}

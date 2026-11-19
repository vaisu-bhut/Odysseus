package com.rajadi.lockdown.notes.data

import android.content.Context
import androidx.core.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Every note, kept on the phone first and synced after, so nothing is lost without signal or when
 * the app is closed. One JSON file plus one .m4a file per voice note. The file is written whole to
 * a new file, flushed to the disk, and only then put in place of the old one, so a power cut leaves
 * the old notes or the new ones, never half a file. A deleted note stays as a tombstone only until
 * the server has heard about it.
 */
object Notes {
    private const val FILE_NAME = "notes.json"
    private const val AUDIO_DIR = "audio"
    private const val PREFS = "notes_store"
    private const val KEY_DAMAGED = "damaged"

    private val lock = Any()
    private val state = MutableStateFlow<List<Note>>(emptyList())
    val items: StateFlow<List<Note>> = state

    private val full = MutableStateFlow(false)

    /** The last change could not be written (the phone's storage is full). It is kept in memory and written with the next change. */
    val unsaved: StateFlow<Boolean> = full

    private val broken = MutableStateFlow(false)

    /** The notes file could not be read: it was put aside and the list started empty. Shown until OK or a restore. */
    val damaged: StateFlow<Boolean> = broken

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (!loaded) {
                broken.value = prefs(context).getBoolean(KEY_DAMAGED, false)
                state.value = read(context)
                loaded = true
            }
        }
    }

    fun get(context: Context, id: String): Note? {
        ensureLoaded(context)
        return state.value.firstOrNull { it.id == id }
    }

    fun newId(): String = UUID.randomUUID().toString()

    /** Where a voice note's recording lives on the phone. */
    fun audioFile(context: Context, id: String): File =
        File(File(context.applicationContext.filesDir, AUDIO_DIR).apply { mkdirs() }, "$id.m4a")

    fun addText(context: Context, text: String, id: String = newId()): Note {
        val now = System.currentTimeMillis()
        val note = Note(id, NoteKind.TEXT, text.take(NoteLogic.MAX_TEXT), now, now, version = 1)
        mutate(context) { list -> if (list.any { it.id == id }) list else list + note }
        return note
    }

    /** A recording already saved at [audioFile] for [id]. */
    fun addVoice(context: Context, id: String, durationMs: Long, caption: String): Note {
        val now = System.currentTimeMillis()
        val note = Note(id, NoteKind.VOICE, caption.take(NoteLogic.MAX_TEXT), now, now, version = 1, durationMs = durationMs)
        // Saving twice (a double tap) keeps one note: two with the same id would break the list.
        mutate(context) { list -> if (list.any { it.id == id }) list else list + note }
        return note
    }

    /** Saves new text (or a new caption). Nothing changes, and nothing is sent, if the text is the same. */
    fun updateText(context: Context, id: String, text: String) = mutate(context) { list ->
        list.map {
            if (it.id == id && !it.deleted && it.text != text) {
                it.copy(text = text.take(NoteLogic.MAX_TEXT), updatedAt = System.currentTimeMillis(), version = it.version + 1, syncError = null)
            } else {
                it
            }
        }
    }

    /** Deleted on the phone at once (the recording too); the server hears about it at the next sync. */
    fun delete(context: Context, id: String) {
        val now = System.currentTimeMillis()
        mutate(context) { list -> list.mapNotNull { if (it.id == id) NoteLogic.deleted(it, now) else it } }
        audioFile(context, id).delete()
    }

    /**
     * About to hand [id], or its recording, to the server. Written down first, so a delete from now
     * on tells the server too, even if no answer ever comes. The note as it is now; null if it is gone.
     */
    fun markSent(context: Context, id: String): Note? {
        mutate(context) { list -> list.map { if (it.id == id && !it.sent) it.copy(sent = true) else it } }
        return get(context, id)
    }

    /**
     * [note] reached the server (or may have) but is no longer on the phone: a tombstone takes its
     * place, so the next sync deletes it on the server, and its recording in storage, too.
     */
    fun tombstoneIfGone(context: Context, note: Note) = mutate(context) { list ->
        if (note.deleted || list.any { it.id == note.id }) list else list + NoteLogic.tombstone(note, System.currentTimeMillis())
    }

    fun markUploaded(context: Context, from: NotesConfig, id: String) = mutate(context) { list ->
        if (!current(context, from)) list else list.map { if (it.id == id) it.copy(audioUploaded = true) else it }
    }

    fun markNotUploaded(context: Context, id: String) = mutate(context) { list ->
        list.map { if (it.id == id) it.copy(audioUploaded = false) else it }
    }

    /** The server has [version]. A deleted note can now be forgotten. */
    fun markSynced(context: Context, from: NotesConfig, id: String, version: Int) = mutate(context) { list ->
        if (!current(context, from)) {
            list
        } else {
            list.mapNotNull {
                when {
                    it.id != id -> it
                    it.deleted && version >= it.version -> null
                    else -> it.copy(syncedVersion = maxOf(it.syncedVersion, version), syncError = null)
                }
            }
        }
    }

    /** The server refused [version]. A newer edit made since then is left alone: it gets its own try. */
    fun setError(context: Context, from: NotesConfig, id: String, version: Int, error: String) = mutate(context) { list ->
        if (!current(context, from)) list else NoteLogic.withError(list, id, version, error)
    }

    /** The server kept a newer version than the one sent: the latest change wins (see [NoteLogic.overServer]). */
    fun overtake(context: Context, from: NotesConfig, server: Note) {
        var gone = false
        mutate(context) { list ->
            if (!current(context, from)) {
                list
            } else {
                list.mapNotNull {
                    if (it.id != server.id) it else NoteLogic.overServer(it, server).also { kept -> gone = kept == null }
                }
            }
        }
        if (gone) audioFile(context, server.id).delete()
    }

    /** Retry after the settings changed, or from the Retry button. */
    fun clearErrors(context: Context) = mutate(context) { list ->
        list.map { if (it.syncError != null) it.copy(syncError = null) else it }
    }

    /** The notes address changed: every live note goes to the new service (see [NoteLogic.forNewServer]). */
    fun forNewServer(context: Context) = mutate(context) { NoteLogic.forNewServer(it) }

    /** Notes from the server (restoring onto a new or reset phone). */
    fun merge(context: Context, fromServer: List<Note>) = mutate(context) { list ->
        val byId = list.associateBy { it.id }.toMutableMap()
        for (server in fromServer) {
            val merged = NoteLogic.mergeFromServer(byId[server.id], server)
            if (merged == null) byId.remove(server.id) else byId[server.id] = merged
        }
        byId.values.toList()
    }

    /** The damaged-file notice was read (OK), or Restore brought the notes back. */
    fun dismissDamaged(context: Context) {
        prefs(context).edit().putBoolean(KEY_DAMAGED, false).apply()
        broken.value = false
    }

    /**
     * Results count only for the settings they were sent with: a sync still running for an old
     * address or token must not mark notes for the new one. Checked under the lock, and Settings are
     * saved before the notes are reset, so no late result slips in between.
     */
    private fun current(context: Context, from: NotesConfig) = Config.stored(context) == from

    private fun mutate(context: Context, change: (List<Note>) -> List<Note>) {
        synchronized(lock) {
            ensureLoaded(context)
            val before = state.value
            val next = change(before)
            // Nothing new: nothing to write, unless the last write is still owed.
            if (next == before && !full.value) return
            state.value = next
            save(context, next)
        }
    }

    /**
     * A full phone must neither crash the app nor lose the change: it stays in memory, the screens
     * say so, and the next change (or the next save of the open note) writes everything.
     */
    private fun save(context: Context, list: List<Note>) {
        full.value = try {
            write(context, list)
            false
        } catch (e: IOException) {
            true
        }
    }

    // ------------------------------------------------------------------ storage

    private fun store(context: Context) = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context): List<Note> {
        val file = store(context)
        if (!file.baseFile.exists()) return emptyList()
        val notes = try {
            val array = JSONArray(String(file.readFully(), Charsets.UTF_8))
            List(array.length()) { i -> fromJson(array.getJSONObject(i)) }
        } catch (e: Exception) {
            // Cut short or zero-filled by a power cut (older builds did not flush the file). Put it
            // aside so nothing ever writes over it, start with no notes (which deletes nothing
            // anywhere), and say so: Restore brings back what was synced.
            putAside(file.baseFile)
            prefs(context).edit().putBoolean(KEY_DAMAGED, true).apply()
            broken.value = true
            return emptyList()
        }
        val unique = NoteLogic.withoutDuplicates(notes)
        // Two notes with one id (from an older build) would crash the list: keep the newest of each.
        if (unique.size != notes.size) save(context, unique)
        return unique
    }

    private fun putAside(f: File) {
        val aside = File(f.parentFile, "$FILE_NAME.broken-${System.currentTimeMillis()}")
        if (!f.renameTo(aside)) runCatching { f.copyTo(aside, overwrite = true) }
    }

    private fun write(context: Context, list: List<Note>) {
        val array = JSONArray()
        list.forEach { array.put(toJson(it)) }
        val file = store(context)
        val out = file.startWrite()
        try {
            out.write(array.toString().toByteArray(Charsets.UTF_8))
            // On the disk before it replaces the old file. A full disk can fail here too; then the
            // old file stays as it was (AtomicFile alone would put the new one in place anyway).
            out.fd.sync()
        } catch (e: IOException) {
            file.failWrite(out)
            throw e
        }
        file.finishWrite(out)
    }

    private fun toJson(n: Note) = JSONObject()
        .put("id", n.id)
        .put("kind", n.kind.name)
        .put("text", n.text)
        .put("createdAt", n.createdAt)
        .put("updatedAt", n.updatedAt)
        .put("version", n.version)
        .put("deleted", n.deleted)
        .put("durationMs", n.durationMs)
        .put("syncedVersion", n.syncedVersion)
        .put("audioUploaded", n.audioUploaded)
        .put("sent", n.sent)
        .apply { n.syncError?.let { put("syncError", it) } }

    private fun fromJson(o: JSONObject) = Note(
        id = o.getString("id"),
        kind = runCatching { NoteKind.valueOf(o.getString("kind")) }.getOrDefault(NoteKind.TEXT),
        text = o.optString("text"),
        createdAt = o.getLong("createdAt"),
        updatedAt = o.getLong("updatedAt"),
        version = o.getInt("version"),
        deleted = o.optBoolean("deleted"),
        durationMs = o.optLong("durationMs"),
        syncedVersion = o.optInt("syncedVersion"),
        audioUploaded = o.optBoolean("audioUploaded"),
        syncError = o.optString("syncError").ifEmpty { null },
        sent = o.optBoolean("sent"),
    )
}

package com.rajadi.lockdown.notes.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Every note, kept on the phone first and synced after, so nothing is lost without signal or when
 * the app is closed. One JSON file (written whole, through a temporary file) plus one .m4a file per
 * voice note. A deleted note stays as a tombstone only until the server has heard about it.
 */
object Notes {
    private const val FILE_NAME = "notes.json"
    private const val AUDIO_DIR = "audio"

    private val lock = Any()
    private val state = MutableStateFlow<List<Note>>(emptyList())
    val items: StateFlow<List<Note>> = state

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (!loaded) {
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
        mutate(context) { list ->
            list.mapNotNull {
                when {
                    it.id != id -> it
                    // Never reached the server, not even its recording: nothing to tell it.
                    it.syncedVersion == 0 && !it.audioUploaded -> null
                    else -> it.copy(deleted = true, text = "", updatedAt = System.currentTimeMillis(), version = it.version + 1, syncError = null)
                }
            }
        }
        audioFile(context, id).delete()
    }

    fun markUploaded(context: Context, id: String) = mutate(context) { list ->
        list.map { if (it.id == id) it.copy(audioUploaded = true) else it }
    }

    fun markNotUploaded(context: Context, id: String) = mutate(context) { list ->
        list.map { if (it.id == id) it.copy(audioUploaded = false) else it }
    }

    /** The server has [version]. A deleted note can now be forgotten. */
    fun markSynced(context: Context, id: String, version: Int) = mutate(context) { list ->
        list.mapNotNull {
            when {
                it.id != id -> it
                it.deleted && version >= it.version -> null
                else -> it.copy(syncedVersion = maxOf(it.syncedVersion, version), syncError = null)
            }
        }
    }

    fun setError(context: Context, id: String, error: String) = mutate(context) { list ->
        list.map { if (it.id == id) it.copy(syncError = error) else it }
    }

    /** Retry after the settings changed, or from the Retry button. */
    fun clearErrors(context: Context) = mutate(context) { list ->
        list.map { if (it.syncError != null) it.copy(syncError = null) else it }
    }

    /** Notes from the server (restoring onto a new or reset phone). */
    fun merge(context: Context, fromServer: List<Note>) = mutate(context) { list ->
        val byId = list.associateBy { it.id }.toMutableMap()
        for (server in fromServer) {
            val merged = NoteLogic.mergeFromServer(byId[server.id], server)
            if (merged == null) byId.remove(server.id) else byId[server.id] = merged
        }
        byId.values.toList()
    }

    private fun mutate(context: Context, change: (List<Note>) -> List<Note>) {
        synchronized(lock) {
            ensureLoaded(context)
            val before = state.value
            val next = change(before)
            if (next == before) return
            write(context, next)
            state.value = next
        }
    }

    // ------------------------------------------------------------------ storage

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    private fun read(context: Context): List<Note> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val array = JSONArray(f.readText())
            List(array.length()) { i -> fromJson(array.getJSONObject(i)) }
        } catch (e: Exception) {
            // Keep the unreadable file for inspection instead of silently losing notes.
            f.renameTo(File(f.parentFile, "$FILE_NAME.broken-${System.currentTimeMillis()}"))
            emptyList()
        }
    }

    private fun write(context: Context, list: List<Note>) {
        val array = JSONArray()
        list.forEach { array.put(toJson(it)) }
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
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
    )
}

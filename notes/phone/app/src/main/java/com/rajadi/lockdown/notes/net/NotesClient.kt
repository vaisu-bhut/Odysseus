package com.rajadi.lockdown.notes.net

import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NotesConfig
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

sealed interface SyncResult {
    data object Done : SyncResult

    /** The service said no; trying again will not help until something changes (token, the note). */
    data class Rejected(val reason: String) : SyncResult

    /** No signal, a timeout, or the service is busy: try again later. [reupload]: send the recording again first. */
    data class RetryLater(val reason: String, val reupload: Boolean = false) : SyncResult
}

data class Page(val notes: List<Note>, val cursor: String, val more: Boolean)

/** Plain HTTPS, no Google services, so it works through Keeper's firewall. */
class NotesClient(private val config: NotesConfig) {

    /** Stores this version of the note on the server. The newer version always wins there. */
    fun put(note: Note): SyncResult {
        val body = JSONObject()
            .put("kind", if (note.kind == NoteKind.VOICE) "voice" else "text")
            .put("text", note.text)
            .put("createdAt", note.createdAt)
            .put("updatedAt", note.updatedAt)
            .put("version", note.version)
            .put("deleted", note.deleted)
        if (note.kind == NoteKind.VOICE && !note.deleted) body.put("audio", JSONObject().put("durationMs", note.durationMs))
        return call { request("PUT", "/notes/" + enc(note.id), body.toString()) }
    }

    /** Asks for an upload link, then sends the recording straight to storage. */
    fun uploadAudio(note: Note, file: File): SyncResult {
        val body = JSONObject().put("type", AUDIO_TYPE).put("size", file.length())
        var link: JSONObject? = null
        val asked = call {
            request("POST", "/notes/" + enc(note.id) + "/audio", body.toString()).also { (code, reply) ->
                if (code == 200) link = JSONObject(reply)
            }
        }
        val upload = link ?: return asked
        return try {
            val connection = (URL(upload.getString("uploadUrl")).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 20_000
                readTimeout = 60_000
                doOutput = true
                setFixedLengthStreamingMode(file.length())
                setRequestProperty("Content-Type", AUDIO_TYPE)
            }
            try {
                file.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
                when (val code = connection.responseCode) {
                    in 200..299 -> SyncResult.Done
                    403 -> SyncResult.RetryLater("The upload link ran out. Trying again.")
                    in 500..599 -> SyncResult.RetryLater("Storage is busy. Trying again soon.")
                    else -> SyncResult.Rejected("The recording was not accepted (error $code).")
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: IOException) {
            SyncResult.RetryLater("Waiting for signal")
        }
    }

    /** Notes changed after [after], for restoring onto this phone. Throws IOException when offline. */
    fun list(after: String): Page {
        val (code, reply) = request("GET", "/notes?limit=200" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
        if (code != 200) throw IOException("Notes service answered $code")
        val root = JSONObject(reply)
        val array = root.getJSONArray("notes")
        val notes = List(array.length()) { i ->
            val o = array.getJSONObject(i)
            Note(
                id = o.getString("id"),
                kind = if (o.getString("kind") == "voice") NoteKind.VOICE else NoteKind.TEXT,
                text = o.optString("text"),
                createdAt = o.getLong("createdAt"),
                updatedAt = o.getLong("updatedAt"),
                version = o.getInt("version"),
                deleted = o.optBoolean("deleted"),
                durationMs = o.optJSONObject("audio")?.optLong("durationMs") ?: 0,
                syncedVersion = o.getInt("version"),
                audioUploaded = o.has("audio"),
            )
        }
        return Page(notes, root.optString("cursor", after), root.optBoolean("more"))
    }

    /** Downloads a voice note's recording into [target]. False when it could not. */
    fun downloadAudio(id: String, target: File): Boolean = try {
        val (code, reply) = request("GET", "/notes/" + enc(id) + "/audio", null)
        if (code != 200) {
            false
        } else {
            val connection = (URL(JSONObject(reply).getString("url")).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
            }
            try {
                if (connection.responseCode != 200) {
                    false
                } else {
                    val part = File(target.parentFile, target.name + ".part")
                    connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                    part.renameTo(target)
                }
            } finally {
                connection.disconnect()
            }
        }
    } catch (e: IOException) {
        false
    } catch (e: JSONException) {
        false
    }

    /** Null when the service answers. Otherwise a short reason. */
    fun check(): String? = try {
        val (code, _) = request("GET", "/health", null)
        if (code == 200) null else "The address answered with error $code. Check it."
    } catch (e: IOException) {
        "Could not reach the notes service: ${e.javaClass.simpleName}"
    }

    private fun call(block: () -> Pair<Int, String>): SyncResult = try {
        val (code, reply) = block()
        when {
            code == 200 || code == 201 -> SyncResult.Done
            code == 401 -> SyncResult.Rejected("The notes service did not accept the token. Check Settings.")
            code == 403 -> SyncResult.Rejected("This token cannot write notes. Use the phone token.")
            // The recording has not arrived (or went missing): send it again, then the note.
            code == 409 -> SyncResult.RetryLater(errorText(reply) ?: "Waiting for the recording.", reupload = true)
            code == 408 || code == 429 || code >= 500 -> SyncResult.RetryLater("The notes service is busy. Trying again soon.")
            else -> SyncResult.Rejected(errorText(reply) ?: "Not accepted (error $code).")
        }
    } catch (e: IOException) {
        SyncResult.RetryLater("Waiting for signal")
    } catch (e: JSONException) {
        SyncResult.RetryLater("Unexpected reply from the notes service. Trying again soon.")
    }

    private fun request(method: String, path: String, body: String?): Pair<Int, String> {
        val connection = (URL(config.url + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer ${config.token}")
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            val reply = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to reply
        } finally {
            connection.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun errorText(reply: String): String? =
        runCatching { JSONObject(reply).optString("error").ifBlank { null } }.getOrNull()

    companion object {
        const val AUDIO_TYPE = "audio/mp4"
    }
}

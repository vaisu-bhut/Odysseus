package com.rajadi.lockdown.notes.net

import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NotesConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

sealed interface SyncResult {
    data object Done : SyncResult

    /** The service already had a newer version of the note ([server]), so it kept that and ignored this one. */
    data class Newer(val server: Note) : SyncResult

    /** The service said no; trying again will not help until something changes (token, the note). */
    data class Rejected(val reason: String) : SyncResult

    /**
     * No signal, a timeout, or the service is busy: try again later. [reupload]: send the recording
     * again first. [onlyThis]: the trouble is with this note's recording alone, so the notes after
     * it can still go.
     */
    data class RetryLater(val reason: String, val reupload: Boolean = false, val onlyThis: Boolean = false) : SyncResult
}

data class Page(val notes: List<Note>, val cursor: String, val more: Boolean)

/** Plain HTTPS, no Google services, so it works through Keeper's firewall. */
class NotesClient(private val config: NotesConfig) {
    @Volatile
    private var stopped = false

    @Volatile
    private var inFlight: HttpURLConnection? = null

    /** The sync run was stopped: close the request in flight, and start no more. */
    fun stop() {
        stopped = true
        inFlight?.disconnect()
    }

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
        return try {
            val (code, reply) = request("PUT", "/notes/" + enc(note.id), body.toString())
            when (code) {
                200, 201 -> {
                    // The reply is what the server keeps: a newer version there means this one was ignored.
                    val kept = noteFrom(JSONObject(reply).getJSONObject("note"))
                    if (kept.version > note.version) SyncResult.Newer(kept) else SyncResult.Done
                }
                // The recording has not arrived (or went missing): send it again, then the note.
                409 -> SyncResult.RetryLater(errorText(reply) ?: "Waiting for the recording.", reupload = true, onlyThis = true)
                else -> answer(code, reply)
            }
        } catch (e: Exception) {
            failed(e)
        }
    }

    /**
     * Asks for an upload link, then sends the recording straight to storage. When storage refuses
     * the link (403) it tries again with a fresh one, a few times; after that it counts as refused.
     */
    fun uploadAudio(note: Note, file: File): SyncResult {
        val ask = JSONObject().put("type", AUDIO_TYPE).put("size", file.length()).toString()
        repeat(UPLOAD_TRIES) {
            val link = try {
                val (code, reply) = request("POST", "/notes/" + enc(note.id) + "/audio", ask)
                when (code) {
                    200 -> JSONObject(reply).getString("uploadUrl")
                    // Here 409 means the server has this note as deleted: asking again changes nothing.
                    409 -> return SyncResult.Rejected(errorText(reply) ?: "That note was deleted.")
                    else -> return answer(code, reply)
                }
            } catch (e: Exception) {
                return failed(e)
            }
            val code = try {
                send(link, file)
            } catch (e: Exception) {
                // Storage could not be reached, or the upload broke off: only this note has to wait.
                return SyncResult.RetryLater(if (e is IOException) "Waiting for signal" else UNEXPECTED, onlyThis = true)
            }
            when (code) {
                in 200..299 -> return SyncResult.Done
                // The link was refused (it may have run out): once more with a fresh one.
                403 -> Unit
                in 500..599 -> return SyncResult.RetryLater("Storage is busy. Trying again soon.", onlyThis = true)
                else -> return SyncResult.Rejected("The recording was not accepted (error $code).")
            }
        }
        return SyncResult.Rejected("Storage refused the recording $UPLOAD_TRIES times (error 403). Check the notes service.")
    }

    /** Notes changed after [after], for restoring onto this phone. Throws IOException when offline. */
    fun list(after: String): Page {
        val (code, reply) = request("GET", "/notes?limit=200" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
        if (code != 200) throw IOException("Notes service answered $code")
        val root = JSONObject(reply)
        val array = root.getJSONArray("notes")
        val notes = List(array.length()) { i -> noteFrom(array.getJSONObject(i)) }
        return Page(notes, root.optString("cursor", after), root.optBoolean("more"))
    }

    /** Downloads a voice note's recording into [target]. False when it could not; no half-made file is left. */
    fun downloadAudio(id: String, target: File): Boolean {
        val part = File(target.parentFile, target.name + ".part")
        return try {
            val (code, reply) = request("GET", "/notes/" + enc(id) + "/audio", null)
            code == 200 && fetch(JSONObject(reply).getString("url"), part) && part.renameTo(target)
        } catch (e: Exception) {
            false
        } finally {
            // Left only by a failed or cut-off download; after the rename it is gone already.
            part.delete()
        }
    }

    /** Null when the service answers. Otherwise a short reason. */
    fun check(): String? = try {
        val (code, _) = request("GET", "/health", null)
        if (code == 200) null else "The address answered with error $code. Check it."
    } catch (e: Exception) {
        addressProblem(e) ?: "Could not reach the notes service: ${e.javaClass.simpleName}"
    }

    /** What an answer other than success means for the note. */
    private fun answer(code: Int, reply: String): SyncResult = when {
        code == 401 -> SyncResult.Rejected("The notes service did not accept the token. Check Settings.")
        code == 403 -> SyncResult.Rejected("This token cannot write notes. Use the phone token.")
        code == 408 || code == 429 || code >= 500 -> SyncResult.RetryLater("The notes service is busy. Trying again soon.")
        else -> SyncResult.Rejected(errorText(reply) ?: "Not accepted (error $code).")
    }

    /**
     * A request to the notes service that did not get through. Any exception, not only a lost
     * signal: a reply that makes no sense must not end the sync for good.
     */
    private fun failed(e: Exception): SyncResult.RetryLater =
        SyncResult.RetryLater(if (e is IOException) addressProblem(e) ?: "Waiting for signal" else UNEXPECTED)

    private fun request(method: String, path: String, body: String?): Pair<Int, String> {
        val connection = connect(config.url + path)
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer ${config.token}")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            val reply = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to reply
        } finally {
            close(connection)
        }
    }

    /** Puts the file at a storage link. The status code. */
    private fun send(link: String, file: File): Int {
        val connection = connect(link)
        try {
            connection.requestMethod = "PUT"
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(file.length())
            connection.setRequestProperty("Content-Type", AUDIO_TYPE)
            file.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
            return connection.responseCode
        } finally {
            close(connection)
        }
    }

    /** Saves the file behind a storage link to [to]. False when storage does not hand it over. */
    private fun fetch(link: String, to: File): Boolean {
        val connection = connect(link)
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            if (connection.responseCode != 200) return false
            connection.inputStream.use { input -> to.outputStream().use { input.copyTo(it) } }
            return true
        } finally {
            close(connection)
        }
    }

    /** Every connection is opened here, so [stop] can close the one in flight. */
    private fun connect(url: String): HttpURLConnection {
        if (stopped) throw IOException("Sync stopped")
        val connection = URL(url).openConnection() as HttpURLConnection
        inFlight = connection
        // Stopped just now: [stop] may have missed this one.
        if (stopped) {
            close(connection)
            throw IOException("Sync stopped")
        }
        return connection
    }

    private fun close(connection: HttpURLConnection) {
        connection.disconnect()
        if (inFlight === connection) inFlight = null
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun errorText(reply: String): String? =
        runCatching { JSONObject(reply).optString("error").ifBlank { null } }.getOrNull()

    /** A note as the server sends it: the server has this version, and the recording if it lists one. */
    private fun noteFrom(o: JSONObject) = Note(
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
        sent = true,
    )

    companion object {
        const val AUDIO_TYPE = "audio/mp4"
        private const val UPLOAD_TRIES = 3
        private const val UNEXPECTED = "Unexpected reply from the notes service. Trying again soon."

        /**
         * What a failed request says about the address in Settings, rather than about the signal:
         * a name that cannot be found, a certificate that does not fit, plain http:// where the
         * phone does not allow it. Null when it is just the signal.
         */
        fun addressProblem(e: Throwable): String? = when {
            e is UnknownHostException -> "Cannot find the notes service. Check the signal, or the address in Settings."
            // A certificate problem, not a connection that broke off half-way.
            e is SSLPeerUnverifiedException ||
                (e is SSLHandshakeException && generateSequence(e.cause) { it.cause }.take(10).any { it is GeneralSecurityException }) ->
                "The secure connection to the notes service failed. Check the address in Settings."
            // The phone allows plain http:// only to the test server on the PC.
            e is UnknownServiceException -> "This address needs https://. Check the address in Settings."
            else -> null
        }
    }
}

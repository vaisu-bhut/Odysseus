package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Getting it to the inbox. */
enum class Status { QUEUED, SENDING, SENT, FAILED }

/** What a note or reply is: a note goes to the PC; a reply answers a message from Gmail or Slack. */
enum class Kind { NOTE, REPLY }

data class OutMessage(
    val id: String,
    val text: String,
    val createdAt: Long,
    val status: Status,
    val key: String? = null,
    val error: String? = null,
    val attempts: Int = 0,
    val sentAt: Long? = null,
    val kind: Kind = Kind.NOTE,
    /** For replies: the key of the message being answered. */
    val replyTo: String? = null,
    /** For replies: what the messages service reports ("pending", "sent", "failed"). */
    val remoteStatus: String? = null,
    val remoteError: String? = null,
)

/**
 * Every note and reply is written to the phone first and only then sent, so nothing is lost when
 * there is no signal or the app is closed mid-send. Oldest first. Finished ones are trimmed to the
 * most recent [KEEP_DONE]; unsent ones are never dropped.
 */
object Outbox {
    private const val FILE_NAME = "outbox.json"
    private const val KEEP_DONE = 200
    const val MAX_TEXT = 2000

    private val lock = Any()
    private val state = MutableStateFlow<List<OutMessage>>(emptyList())
    val items: StateFlow<List<OutMessage>> = state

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

    fun add(context: Context, text: String, kind: Kind = Kind.NOTE, replyTo: String? = null): OutMessage {
        val message = OutMessage(
            id = UUID.randomUUID().toString(),
            text = text.take(MAX_TEXT),
            createdAt = System.currentTimeMillis(),
            status = Status.QUEUED,
            kind = kind,
            replyTo = replyTo,
        )
        mutate(context) { it + message }
        return message
    }

    /** The oldest message still to send. One left in SENDING by a killed process is sent again; the inbox ignores repeats. */
    fun nextPending(context: Context): OutMessage? {
        ensureLoaded(context)
        return state.value.firstOrNull { it.status == Status.QUEUED || it.status == Status.SENDING }
    }

    fun hasPending(context: Context): Boolean = nextPending(context) != null

    /** Replies that reached the inbox but whose final result is not known yet. */
    fun repliesAwaitingResult(context: Context): List<OutMessage> {
        ensureLoaded(context)
        return state.value.filter { it.kind == Kind.REPLY && it.status == Status.SENT && it.remoteStatus !in setOf("sent", "failed") }
    }

    fun update(context: Context, id: String, change: (OutMessage) -> OutMessage) =
        mutate(context) { list -> list.map { if (it.id == id) change(it) else it } }

    fun retry(context: Context, id: String) =
        update(context, id) { it.copy(status = Status.QUEUED, error = null) }

    /** After the settings change, try everything that was refused again. */
    fun requeueFailed(context: Context) =
        mutate(context) { list -> list.map { if (it.status == Status.FAILED) it.copy(status = Status.QUEUED, error = null) else it } }

    /** Applies the results the inbox reports for replies, matched by id. */
    fun applyReplyResults(context: Context, results: Map<String, Pair<String, String?>>) {
        if (results.isEmpty()) return
        mutate(context) { list ->
            list.map { m ->
                val r = results[m.id]
                if (m.kind == Kind.REPLY && r != null && (m.remoteStatus != r.first || m.remoteError != r.second)) {
                    m.copy(remoteStatus = r.first, remoteError = r.second)
                } else {
                    m
                }
            }
        }
    }

    private fun mutate(context: Context, change: (List<OutMessage>) -> List<OutMessage>) {
        synchronized(lock) {
            ensureLoaded(context)
            val before = state.value
            val next = trim(change(before))
            if (next == before) return
            write(context, next)
            state.value = next
        }
    }

    private fun trim(list: List<OutMessage>): List<OutMessage> {
        val done = list.count { it.status == Status.SENT }
        if (done <= KEEP_DONE) return list
        var drop = done - KEEP_DONE
        return list.filter { m ->
            if (m.status == Status.SENT && drop > 0) {
                drop--
                false
            } else {
                true
            }
        }
    }

    // ------------------------------------------------------------------ storage

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    private fun read(context: Context): List<OutMessage> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val array = JSONArray(f.readText())
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                OutMessage(
                    id = o.getString("id"),
                    text = o.getString("text"),
                    createdAt = o.getLong("createdAt"),
                    status = runCatching { Status.valueOf(o.getString("status")) }.getOrDefault(Status.QUEUED),
                    key = o.optString("key").ifEmpty { null },
                    error = o.optString("error").ifEmpty { null },
                    attempts = o.optInt("attempts"),
                    sentAt = if (o.has("sentAt")) o.getLong("sentAt") else null,
                    kind = runCatching { Kind.valueOf(o.optString("kind", "NOTE")) }.getOrDefault(Kind.NOTE),
                    replyTo = o.optString("replyTo").ifEmpty { null },
                    remoteStatus = o.optString("remoteStatus").ifEmpty { null },
                    remoteError = o.optString("remoteError").ifEmpty { null },
                )
            }
        } catch (e: Exception) {
            // Keep the unreadable file for inspection instead of silently losing messages.
            f.renameTo(File(f.parentFile, "$FILE_NAME.broken-${System.currentTimeMillis()}"))
            emptyList()
        }
    }

    private fun write(context: Context, list: List<OutMessage>) {
        val array = JSONArray()
        list.forEach { m ->
            array.put(
                JSONObject()
                    .put("id", m.id)
                    .put("text", m.text)
                    .put("createdAt", m.createdAt)
                    .put("status", m.status.name)
                    .put("attempts", m.attempts)
                    .put("kind", m.kind.name)
                    .apply {
                        m.key?.let { put("key", it) }
                        m.error?.let { put("error", it) }
                        m.sentAt?.let { put("sentAt", it) }
                        m.replyTo?.let { put("replyTo", it) }
                        m.remoteStatus?.let { put("remoteStatus", it) }
                        m.remoteError?.let { put("remoteError", it) }
                    },
            )
        }
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }
}

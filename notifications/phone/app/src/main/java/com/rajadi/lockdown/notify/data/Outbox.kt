package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Status { QUEUED, SENDING, SENT, FAILED }

data class OutMessage(
    val id: String,
    val text: String,
    val createdAt: Long,
    val status: Status,
    val key: String? = null,
    val error: String? = null,
    val attempts: Int = 0,
    val sentAt: Long? = null,
)

/**
 * Every message is written to the phone first and only then sent, so nothing is lost when
 * there is no signal or the app is closed mid-send. Oldest first. Sent messages are trimmed
 * to the most recent [KEEP_SENT]; unsent ones are never dropped.
 */
object Outbox {
    private const val FILE_NAME = "outbox.json"
    private const val KEEP_SENT = 200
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

    fun add(context: Context, text: String): OutMessage {
        val message = OutMessage(
            id = UUID.randomUUID().toString(),
            text = text.take(MAX_TEXT),
            createdAt = System.currentTimeMillis(),
            status = Status.QUEUED,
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

    fun update(context: Context, id: String, change: (OutMessage) -> OutMessage) =
        mutate(context) { list -> list.map { if (it.id == id) change(it) else it } }

    fun retry(context: Context, id: String) =
        update(context, id) { it.copy(status = Status.QUEUED, error = null) }

    /** After the settings change, try everything that was refused again. */
    fun requeueFailed(context: Context) =
        mutate(context) { list -> list.map { if (it.status == Status.FAILED) it.copy(status = Status.QUEUED, error = null) else it } }

    private fun mutate(context: Context, change: (List<OutMessage>) -> List<OutMessage>) {
        synchronized(lock) {
            ensureLoaded(context)
            val next = trim(change(state.value))
            write(context, next)
            state.value = next
        }
    }

    private fun trim(list: List<OutMessage>): List<OutMessage> {
        val sent = list.count { it.status == Status.SENT }
        if (sent <= KEEP_SENT) return list
        var drop = sent - KEEP_SENT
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
                    .apply {
                        m.key?.let { put("key", it) }
                        m.error?.let { put("error", it) }
                        m.sentAt?.let { put("sentAt", it) }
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

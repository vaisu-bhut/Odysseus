package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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
    /** For replies: what the messages service reports ("pending", "sent", "failed"), or [Outbox.UNKNOWN_RESULT]. */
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

    /** A reply whose result can no longer come (see [OutboxRules.giveUp] and [OutboxRules.closeOutReplies]). */
    const val UNKNOWN_RESULT = "unknown"
    private const val UNREADABLE = "Saved notes could not be read. The damaged file is kept on the phone."
    private const val NOT_SAVED = "Notes could not be saved on the phone (is it full?). Until then they are kept only while the app runs."

    private val lock = Any()
    private val state = MutableStateFlow<List<OutMessage>>(emptyList())
    val items: StateFlow<List<OutMessage>> = state
    private val trouble = MutableStateFlow<String?>(null)

    /** A problem with the phone's own copy, shown on the main screen; null when all is well. */
    val problem: StateFlow<String?> = trouble

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (!loaded) {
                when (val saved = file(context).read(::parse)) {
                    is Saved.Read -> state.value = saved.value
                    Saved.None -> Unit
                    // Say so instead of quietly starting empty; the damaged file is kept for recovery.
                    Saved.Damaged -> trouble.value = UNREADABLE
                }
                loaded = true
            }
        }
    }

    fun dismissProblem() {
        trouble.value = null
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

    /** The oldest message still to send. */
    fun nextPending(context: Context): OutMessage? {
        ensureLoaded(context)
        return state.value.firstOrNull(OutboxRules::pending)
    }

    fun hasPending(context: Context): Boolean = nextPending(context) != null

    /** Replies that reached the inbox but whose final result is not known yet. */
    fun repliesAwaitingResult(context: Context): List<OutMessage> {
        ensureLoaded(context)
        return state.value.filter(OutboxRules::awaitingResult)
    }

    /** Marks the oldest unsent message as being sent and returns it (see [OutboxRules.claimNext]). */
    fun claimNext(context: Context): OutMessage? = synchronized(lock) {
        ensureLoaded(context)
        val (next, claimed) = OutboxRules.claimNext(state.value) ?: return null
        commit(context, next)
        claimed
    }

    /** Writes a sending pass's result, unless the message moved on meanwhile (see [OutboxRules.settle]). */
    fun settle(context: Context, id: String, attempt: Int, change: (OutMessage) -> OutMessage): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val next = OutboxRules.settle(state.value, id, attempt, change) ?: return false
        commit(context, next)
        true
    }

    fun retry(context: Context, id: String) =
        mutate(context) { list -> list.map { if (it.id == id) it.copy(status = Status.QUEUED, error = null) else it } }

    /** After the settings change, try everything that was refused again. */
    fun requeueFailed(context: Context) =
        mutate(context) { list -> list.map { if (it.status == Status.FAILED) it.copy(status = Status.QUEUED, error = null) else it } }

    /** Applies the results the inbox reports for replies, matched by id. */
    fun applyReplyResults(context: Context, results: Map<String, Pair<String, String?>>) {
        if (results.isEmpty()) return
        mutate(context) { OutboxRules.applyReplyResults(it, results) }
    }

    /** Stops waiting for results the inbox can no longer have (it keeps replies 30 days). */
    fun giveUpWaiting(context: Context, now: Long) = mutate(context) { OutboxRules.giveUp(it, now) }

    /** The inbox address changed: replies to the old inbox's messages can neither go out nor come back. */
    fun closeOutReplies(context: Context) = mutate(context, OutboxRules::closeOutReplies)

    private fun mutate(context: Context, change: (List<OutMessage>) -> List<OutMessage>) {
        synchronized(lock) {
            ensureLoaded(context)
            commit(context, change(state.value))
        }
    }

    /** Saved first, then shown. A failed save keeps the change in memory, to be saved with the next one. */
    private fun commit(context: Context, changed: List<OutMessage>) {
        val next = trim(changed)
        if (next == state.value) return
        try {
            file(context).write(toJson(next))
            if (trouble.value == NOT_SAVED) trouble.value = null
        } catch (e: IOException) {
            trouble.value = NOT_SAVED
        }
        state.value = next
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

    private fun file(context: Context) = SafeFile(context.applicationContext.filesDir, FILE_NAME)

    private fun parse(text: String): List<OutMessage> {
        val array = JSONArray(text)
        return List(array.length()) { i ->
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
    }

    private fun toJson(list: List<OutMessage>): String {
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
        return array.toString()
    }
}

/** The list changes behind [Outbox], as plain functions so they are unit-tested without a phone. */
internal object OutboxRules {
    /** How long the inbox keeps a reply, and so how long its result can still come. */
    const val KEEP_DAYS = 30
    private const val DAY_MS = 86_400_000L

    /** Allowance for the phone's clock when a reply's time on the inbox is not known. */
    private const val CLOCK_MARGIN_MS = 3_600_000L
    private val FINAL = setOf("sent", "failed", Outbox.UNKNOWN_RESULT)

    fun pending(m: OutMessage) = m.status == Status.QUEUED || m.status == Status.SENDING

    fun awaitingResult(m: OutMessage) = m.kind == Kind.REPLY && m.status == Status.SENT && m.remoteStatus !in FINAL

    /**
     * Marks the oldest unsent message as being sent, one attempt more. One left in SENDING by a
     * stopped or killed pass is sent again; the inbox ignores repeats. Null when nothing waits.
     */
    fun claimNext(list: List<OutMessage>): Pair<List<OutMessage>, OutMessage>? {
        val next = list.firstOrNull(::pending) ?: return null
        // The last error stays visible while trying again, so the list can say why it is retrying.
        val claimed = next.copy(status = Status.SENDING, attempts = next.attempts + 1)
        return list.map { if (it.id == next.id) claimed else it } to claimed
    }

    /**
     * Applies a pass's result only while that pass still owns the message: still SENDING, with the
     * attempt it made. Otherwise a pass that was stopped could undo what a newer one found (an item
     * already on the PC back to "Waiting for signal"). Null when nothing is written.
     */
    fun settle(list: List<OutMessage>, id: String, attempt: Int, change: (OutMessage) -> OutMessage): List<OutMessage>? {
        val m = list.firstOrNull { it.id == id } ?: return null
        if (m.status != Status.SENDING || m.attempts != attempt) return null
        return list.map { if (it.id == id) change(it) else it }
    }

    /** Results from the inbox, matched by reply id. A reply that stopped waiting on the phone stays as it is. */
    fun applyReplyResults(list: List<OutMessage>, results: Map<String, Pair<String, String?>>): List<OutMessage> =
        list.map { m ->
            val r = results[m.id]
            if (r != null && awaitingResult(m) && (m.remoteStatus != r.first || m.remoteError != r.second)) {
                m.copy(remoteStatus = r.first, remoteError = r.second)
            } else {
                m
            }
        }

    /** When the inbox stored a reply: from its key ("<13-digit ms>_<id>"), else the phone's time less a margin. */
    fun serverTime(m: OutMessage): Long =
        m.key?.take(13)?.toLongOrNull() ?: ((m.sentAt ?: m.createdAt) - CLOCK_MARGIN_MS)

    /** After [KEEP_DAYS] the inbox has deleted a reply, so its result can never come: stop waiting, and say so. */
    fun giveUp(list: List<OutMessage>, now: Long): List<OutMessage> = list.map {
        if (awaitingResult(it) && now - serverTime(it) > KEEP_DAYS * DAY_MS) {
            it.copy(remoteStatus = Outbox.UNKNOWN_RESULT, remoteError = "No result came back within $KEEP_DAYS days.")
        } else {
            it
        }
    }

    /**
     * The inbox address changed. Unsent replies answer messages of the old inbox, so they are set
     * aside; sent ones will never hear back from the new inbox. Notes are untouched: they go to
     * whichever inbox is set up.
     */
    fun closeOutReplies(list: List<OutMessage>): List<OutMessage> = list.map {
        when {
            it.kind != Kind.REPLY -> it
            pending(it) -> it.copy(status = Status.FAILED, error = "the inbox address changed")
            awaitingResult(it) -> it.copy(
                remoteStatus = Outbox.UNKNOWN_RESULT,
                remoteError = "The inbox address changed, so the result is not known.",
            )
            else -> it
        }
    }
}

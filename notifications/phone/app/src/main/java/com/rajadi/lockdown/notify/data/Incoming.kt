package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** A message from Gmail, Slack or another platform, as the phone keeps it. */
data class InMessage(
    val key: String,
    val id: String,
    val platform: String,
    val chat: String,
    val sender: String,
    val text: String,
    val sentAt: Long,
    val receivedAt: Long,
    /** "now" (notified right away) or "later" (waits for the digest). */
    val priority: String,
    val canReply: Boolean,
    val seen: Boolean = false,
    /** Announced: notified right away, counted in a digest, or passed over by the silent first check. */
    val notified: Boolean = false,
    /** Out of the notification shade without being opened: the Inbox list was on screen after it came. */
    val cleared: Boolean = false,
)

/** What [InboxState.merge] did: the new state, and the right-away messages to announce now. */
data class Merged(val state: InboxState, val announced: List<InMessage>)

/**
 * Everything the phone keeps about its inbox, as one value, so each change is worked out in plain
 * Kotlin (unit-tested without a phone) and saved in one write.
 */
data class InboxState(
    /** Newest first. */
    val messages: List<InMessage> = emptyList(),
    /** The reading position: the key of the newest message read from the inbox. */
    val cursor: String = "",
    val lastDigestAt: Long = 0,
    /** False until a check after setup has read the whole inbox; until then checks stay silent. */
    val fetchedOnce: Boolean = false,
) {
    /**
     * Adds messages not seen before (matched by key) and, in the same step, marks the right-away
     * messages announced now, so a crash cannot announce one twice. [complete]: the check read to the
     * end of the inbox. [announce]: notifications can show; when they cannot, nothing is marked and
     * the messages are announced once they can.
     */
    fun merge(fresh: List<InMessage>, newCursor: String, complete: Boolean, announce: Boolean, now: Long, keep: Int = KEEP): Merged {
        // First check after setup: show what is there, but do not ring for a month of old messages.
        // It stays silent until a check gets to the end, however many checks that takes.
        val silent = !fetchedOnce
        val known = messages.map { it.key }.toHashSet()
        val added = fresh.filter { known.add(it.key) }.map { if (silent) it.copy(notified = true, cleared = true) else it }
        var next = (added + messages).sortedByDescending { it.key }.take(keep)
        // Also right-away messages that came while notifications were off.
        val announced = if (silent || !announce) {
            emptyList()
        } else {
            next.filter { it.priority == "now" && !it.notified && !it.seen && !it.cleared }.map { it.copy(notified = true) }
        }
        if (announced.isNotEmpty()) {
            val keys = announced.map { it.key }.toSet()
            next = next.map { if (it.key in keys) it.copy(notified = true) else it }
        }
        val finished = silent && complete
        val state = copy(
            messages = next,
            cursor = if (newCursor > cursor) newCursor else cursor,
            fetchedOnce = fetchedOnce || finished,
            // Old messages are not a digest: the next one is the next 12:00 or 18:00.
            lastDigestAt = if (finished) now else lastDigestAt,
        )
        return Merged(state, announced)
    }

    fun markSeen(key: String) = copy(messages = messages.map { if (it.key == key && !it.seen) it.copy(seen = true) else it })

    /** The Inbox list was on screen: what the notifications were saying is in front of you now. */
    fun clearShade() = copy(messages = messages.map { if (it.cleared) it else it.copy(cleared = true) })

    /**
     * Takes the digest due at [slot] (12:00 or 18:00), unless it was taken already (then null). It
     * counts every unread digest message still waiting, not only the ones since the last digest.
     */
    fun takeDigest(slot: Long, now: Long): InboxState? {
        if (lastDigestAt >= slot) return null
        return copy(
            messages = messages.map {
                if (it.priority == "later" && !it.notified && !it.seen && !it.cleared) it.copy(notified = true) else it
            },
            lastDigestAt = now,
        )
    }

    companion object {
        const val KEEP = 300
    }
}

/** The phone's copy of its inbox, newest first, plus the reading position and digest bookkeeping. */
object Incoming {
    private const val FILE_NAME = "incoming.json"
    private const val UNREADABLE = "Saved messages could not be read, so the inbox is read again from the start."
    private const val NOT_SAVED = "Messages could not be saved on the phone (is it full?)."

    private val lock = Any()
    private var saved = InboxState()
    private val state = MutableStateFlow<List<InMessage>>(emptyList())
    val items: StateFlow<List<InMessage>> = state
    private val trouble = MutableStateFlow<String?>(null)

    /** A problem with the phone's own copy, shown on the main screen; null when all is well. */
    val problem: StateFlow<String?> = trouble

    /** Goes up when the inbox address changes, so a check that started before cannot write into the new inbox. */
    @Volatile
    var generation = 0
        private set

    @Volatile
    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (!loaded) {
                when (val read = file(context).read(::parse)) {
                    is Saved.Read -> {
                        saved = read.value
                        state.value = read.value.messages
                    }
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

    fun cursor(context: Context): String {
        ensureLoaded(context)
        return saved.cursor
    }

    /**
     * See [InboxState.merge]. Returns the messages to announce now, or null when the inbox address
     * changed since [generation] was read (the messages belong to the old inbox and are dropped).
     */
    fun merge(
        context: Context,
        generation: Int,
        fresh: List<InMessage>,
        newCursor: String,
        complete: Boolean,
        announce: Boolean,
        now: Long = System.currentTimeMillis(),
    ): List<InMessage>? = synchronized(lock) {
        ensureLoaded(context)
        if (generation != this.generation) return null
        val merged = saved.merge(fresh, newCursor, complete, announce, now)
        commit(context, merged.state)
        merged.announced
    }

    fun markSeen(context: Context, key: String) = change(context) { it.markSeen(key) }

    fun clearShade(context: Context) = change(context) { it.clearShade() }

    /** True when the digest due at [slot] was taken now (see [InboxState.takeDigest]). */
    fun takeDigest(context: Context, slot: Long, now: Long): Boolean = synchronized(lock) {
        ensureLoaded(context)
        val next = saved.takeDigest(slot, now) ?: return false
        commit(context, next)
        true
    }

    /** A new inbox address: start over, with a silent first check, as after setup. */
    fun reset(context: Context) = synchronized(lock) {
        ensureLoaded(context)
        generation++
        commit(context, InboxState())
    }

    private fun change(context: Context, f: (InboxState) -> InboxState) = synchronized(lock) {
        ensureLoaded(context)
        commit(context, f(saved))
    }

    /** Saved first, then shown. A failed save keeps the change in memory, to be saved with the next one. */
    private fun commit(context: Context, next: InboxState) {
        if (next == saved) return
        try {
            file(context).write(toJson(next))
            if (trouble.value == NOT_SAVED) trouble.value = null
        } catch (e: IOException) {
            trouble.value = NOT_SAVED
        }
        saved = next
        state.value = next.messages
    }

    // ------------------------------------------------------------------ storage

    private fun file(context: Context) = SafeFile(context.applicationContext.filesDir, FILE_NAME)

    private fun parse(text: String): InboxState {
        val root = JSONObject(text)
        val array = root.optJSONArray("messages") ?: JSONArray()
        val messages = List(array.length()) { i ->
            val o = array.getJSONObject(i)
            fromJson(o).copy(
                seen = o.optBoolean("seen"),
                notified = o.optBoolean("notified"),
                // Saved before the shade was rebuilt from this list: those messages were handled then.
                cleared = o.optBoolean("cleared", true),
            )
        }
        return InboxState(messages, root.optString("cursor"), root.optLong("lastDigestAt"), root.optBoolean("fetchedOnce"))
    }

    private fun toJson(s: InboxState): String {
        val array = JSONArray()
        s.messages.forEach { m ->
            array.put(
                JSONObject()
                    .put("key", m.key).put("id", m.id).put("platform", m.platform).put("chat", m.chat)
                    .put("sender", m.sender).put("text", m.text).put("sentAt", m.sentAt).put("receivedAt", m.receivedAt)
                    .put("priority", m.priority).put("canReply", m.canReply).put("seen", m.seen).put("notified", m.notified)
                    .put("cleared", m.cleared),
            )
        }
        return JSONObject().put("cursor", s.cursor).put("lastDigestAt", s.lastDigestAt).put("fetchedOnce", s.fetchedOnce)
            .put("messages", array).toString()
    }

    fun fromJson(o: JSONObject) = InMessage(
        key = o.getString("key"),
        id = o.getString("id"),
        platform = o.getString("platform"),
        chat = o.optString("chat"),
        sender = o.getString("sender"),
        text = o.getString("text"),
        sentAt = o.getLong("sentAt"),
        receivedAt = o.getLong("receivedAt"),
        priority = o.optString("priority", "later"),
        canReply = o.optBoolean("canReply"),
    )
}

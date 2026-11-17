package com.rajadi.lockdown.notify.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
    val notified: Boolean = false,
)

/** The phone's copy of its inbox, newest first, plus the reading position and digest bookkeeping. */
object Incoming {
    private const val FILE_NAME = "incoming.json"
    private const val KEEP = 300

    private val lock = Any()
    private val state = MutableStateFlow<List<InMessage>>(emptyList())
    val items: StateFlow<List<InMessage>> = state

    @Volatile
    private var loaded = false
    private var cursor = ""
    private var lastDigestAt = 0L
    private var fetchedOnce = false

    /** False until the first successful check after setup (that one stays silent). */
    fun fetchedOnce(context: Context): Boolean {
        ensureLoaded(context)
        return fetchedOnce
    }

    fun markFetched(context: Context) = synchronized(lock) {
        ensureLoaded(context)
        if (!fetchedOnce) {
            fetchedOnce = true
            write(context)
        }
    }

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (!loaded) {
                read(context)
                loaded = true
            }
        }
    }

    fun cursor(context: Context): String {
        ensureLoaded(context)
        return cursor
    }

    fun lastDigestAt(context: Context): Long {
        ensureLoaded(context)
        return lastDigestAt
    }

    /** Adds messages not seen before (matched by key). Returns the new ones. */
    fun merge(context: Context, fresh: List<InMessage>, newCursor: String): List<InMessage> = synchronized(lock) {
        ensureLoaded(context)
        val known = state.value.map { it.key }.toHashSet()
        val added = fresh.filter { known.add(it.key) }
        val next = (added + state.value).sortedByDescending { it.key }.take(KEEP)
        if (newCursor > cursor) cursor = newCursor
        state.value = next
        write(context)
        added
    }

    fun markSeen(context: Context, key: String) = change(context) { if (it.key == key && !it.seen) it.copy(seen = true) else it }

    fun markNotified(context: Context, keys: Set<String>) = change(context) { if (it.key in keys) it.copy(notified = true) else it }

    fun digestSent(context: Context, at: Long) = synchronized(lock) {
        ensureLoaded(context)
        lastDigestAt = at
        write(context)
    }

    fun unnotifiedLater(context: Context): List<InMessage> {
        ensureLoaded(context)
        return state.value.filter { it.priority == "later" && !it.notified && !it.seen }
    }

    fun unseenCount(): Int = state.value.count { !it.seen }

    private fun change(context: Context, f: (InMessage) -> InMessage) = synchronized(lock) {
        ensureLoaded(context)
        val next = state.value.map(f)
        if (next != state.value) {
            state.value = next
            write(context)
        }
    }

    // ------------------------------------------------------------------ storage

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE_NAME)

    private fun read(context: Context) {
        val f = file(context)
        if (!f.exists()) return
        try {
            val root = JSONObject(f.readText())
            cursor = root.optString("cursor")
            lastDigestAt = root.optLong("lastDigestAt")
            fetchedOnce = root.optBoolean("fetchedOnce")
            val array = root.optJSONArray("messages") ?: JSONArray()
            state.value = List(array.length()) { i ->
                val o = array.getJSONObject(i)
                InMessage(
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
                    seen = o.optBoolean("seen"),
                    notified = o.optBoolean("notified"),
                )
            }
        } catch (e: Exception) {
            f.renameTo(File(f.parentFile, "$FILE_NAME.broken-${System.currentTimeMillis()}"))
        }
    }

    private fun write(context: Context) {
        val array = JSONArray()
        state.value.forEach { m ->
            array.put(
                JSONObject()
                    .put("key", m.key).put("id", m.id).put("platform", m.platform).put("chat", m.chat)
                    .put("sender", m.sender).put("text", m.text).put("sentAt", m.sentAt).put("receivedAt", m.receivedAt)
                    .put("priority", m.priority).put("canReply", m.canReply).put("seen", m.seen).put("notified", m.notified),
            )
        }
        val root = JSONObject().put("cursor", cursor).put("lastDigestAt", lastDigestAt).put("fetchedOnce", fetchedOnce)
            .put("messages", array)
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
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

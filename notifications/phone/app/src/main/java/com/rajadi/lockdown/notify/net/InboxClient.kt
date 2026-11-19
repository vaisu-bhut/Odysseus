package com.rajadi.lockdown.notify.net

import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.OutMessage
import com.rajadi.lockdown.notify.data.OutboxRules
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

sealed interface SendResult {
    data class Sent(val key: String) : SendResult
    /** The inbox said no; trying again will not help until something changes (token, text). */
    data class Rejected(val reason: String) : SendResult
    /** No signal, a timeout, or the server is busy: try again later. */
    data class RetryLater(val reason: String) : SendResult
}

data class Page(val messages: List<InMessage>, val cursor: String, val more: Boolean)

/** The inbox answered but would not hand over messages (wrong token, for example). */
class InboxRefused(reason: String) : IOException(reason)

/** The inbox is busy or overloaded (timeout, too many requests, a server error): try again soon. */
class InboxBusy(reason: String) : IOException(reason)

/** Plain HTTPS, no Google services, so it works through Keeper's firewall. */
class InboxClient(private val config: InboxConfig) {

    /** Sends a note to the PC, or a reply to a Gmail or Slack message. */
    fun send(message: OutMessage): SendResult {
        val (path, body, field) = when (message.kind) {
            Kind.NOTE -> Triple(
                "/messages",
                JSONObject().put("id", message.id).put("text", message.text).put("createdAt", message.createdAt),
                "message",
            )
            Kind.REPLY -> Triple(
                "/replies",
                JSONObject().put("id", message.id).put("text", message.text).put("messageKey", message.replyTo ?: ""),
                "reply",
            )
        }
        return try {
            val (code, reply) = request("POST", path, body.toString())
            when {
                code == 200 || code == 201 -> SendResult.Sent(JSONObject(reply).getJSONObject(field).getString("key"))
                code == 401 -> SendResult.Rejected("The inbox did not accept the token. Check Settings.")
                code == 403 -> SendResult.Rejected(
                    if (message.kind == Kind.REPLY) "This token cannot reply. Make new tokens (see the README)." else "This token cannot send. Use the phone token.",
                )
                code == 404 && message.kind == Kind.REPLY -> SendResult.Rejected("That message is no longer in the inbox.")
                busy(code) -> SendResult.RetryLater("The inbox is busy. Trying again soon.")
                else -> SendResult.Rejected(errorText(reply) ?: "Not accepted (error $code).")
            }
        } catch (e: IOException) {
            SendResult.RetryLater("Waiting for signal")
        } catch (e: JSONException) {
            SendResult.RetryLater("Unexpected reply from the inbox. Trying again soon.")
        }
    }

    /** Messages for the phone after [after]. Throws IOException when offline, [InboxBusy] or [InboxRefused]. */
    fun incoming(after: String): Page {
        val (code, reply) = request("GET", "/incoming?limit=100" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
        expectOk(code)
        val root = JSONObject(reply)
        val array = root.getJSONArray("messages")
        val messages = List(array.length()) { Incoming.fromJson(array.getJSONObject(it)) }
        return Page(messages, root.optString("cursor", after), root.optBoolean("more"))
    }

    /**
     * Results of the replies in [waiting], by reply id: (status, error). Reads the phone's replies
     * from just before the oldest one waiting, not from the very first, and stops once all are found.
     */
    fun replyResults(waiting: List<OutMessage>): Map<String, Pair<String, String?>> =
        ReplyScan.collect(waiting.map { it.id }.toSet(), ReplyScan.startAfter(waiting), ::repliesPage)

    private fun repliesPage(after: String): ReplyScan.Page {
        val (code, reply) = request("GET", "/replies?limit=100" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
        expectOk(code)
        val root = JSONObject(reply)
        val array = root.getJSONArray("replies")
        val replies = List(array.length()) { i ->
            val r = array.getJSONObject(i)
            ReplyScan.Reply(r.getString("id"), r.getString("status"), r.optString("error").ifEmpty { null })
        }
        return ReplyScan.Page(replies, root.optString("cursor", after), root.optBoolean("more"))
    }

    /** Null when the inbox answers and takes the token. Otherwise a short reason. */
    fun check(): String? = try {
        val (health, _) = request("GET", "/health", null)
        if (health != 200) {
            "The address answered with error $health. Check it."
        } else {
            val (code, _) = request("GET", "/incoming?limit=1", null)
            refusal(code)
        }
    } catch (e: IOException) {
        "Could not reach the inbox: ${e.javaClass.simpleName}"
    }

    /** Timeouts, too many requests and server errors: worth trying again soon, unlike a refusal. */
    private fun busy(code: Int) = code == 408 || code == 429 || code >= 500

    /** Throws unless the inbox handed over what was asked: [InboxBusy] when trying again soon may help. */
    private fun expectOk(code: Int) {
        if (code == 200) return
        if (busy(code)) throw InboxBusy("The inbox is busy (error $code). Trying again soon.")
        throw InboxRefused(refusal(code) ?: "The inbox answered with error $code.")
    }

    /** Why the inbox did not hand over what was asked, or null when it did. */
    private fun refusal(code: Int): String? = when {
        code == 200 -> null
        code == 401 -> "The inbox did not accept the token. Check Settings."
        code == 403 -> "This token cannot read the inbox. Use the phone token."
        busy(code) -> "The inbox is busy (error $code). Try again in a minute."
        else -> "The inbox answered with error $code."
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
}

/** Finding the results of the phone's replies. Plain Kotlin, so it is unit-tested without a phone. */
internal object ReplyScan {
    data class Reply(val id: String, val status: String, val error: String?)

    data class Page(val replies: List<Reply>, val cursor: String, val more: Boolean)

    /** At most this many pages of 100 per check; the next check starts from the same place. */
    const val MAX_PAGES = 20

    /** Just before the oldest reply still waiting, as a cursor the inbox takes (13 digits of time). */
    fun startAfter(waiting: List<OutMessage>): String {
        val oldest = waiting.minOfOrNull(OutboxRules::serverTime) ?: return ""
        return (oldest - 1).coerceAtLeast(0).toString().padStart(13, '0')
    }

    /** Reads pages from [after] until every reply in [ids] has been seen or the inbox has no more. */
    fun collect(ids: Set<String>, after: String, page: (String) -> Page): Map<String, Pair<String, String?>> {
        val found = HashMap<String, Pair<String, String?>>()
        if (ids.isEmpty()) return found
        var cursor = after
        repeat(MAX_PAGES) {
            val p = page(cursor)
            for (r in p.replies) if (r.id in ids) found[r.id] = r.status to r.error
            if (found.size == ids.size || !p.more) return found
            cursor = p.cursor
        }
        return found
    }
}

package com.rajadi.lockdown.notify.net

import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.OutMessage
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
                code == 408 || code == 429 || code >= 500 -> SendResult.RetryLater("The inbox is busy. Trying again soon.")
                else -> SendResult.Rejected(errorText(reply) ?: "Not accepted (error $code).")
            }
        } catch (e: IOException) {
            SendResult.RetryLater("Waiting for signal")
        } catch (e: JSONException) {
            SendResult.RetryLater("Unexpected reply from the inbox. Trying again soon.")
        }
    }

    /** Messages for the phone after [after]. Throws IOException when offline. */
    fun incoming(after: String): Page {
        val (code, reply) = request("GET", "/incoming?limit=100" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
        refusal(code)?.let { throw InboxRefused(it) }
        val root = JSONObject(reply)
        val array = root.getJSONArray("messages")
        val messages = List(array.length()) { Incoming.fromJson(array.getJSONObject(it)) }
        return Page(messages, root.optString("cursor", after), root.optBoolean("more"))
    }

    /** Results of the phone's replies, by reply id: (status, error). */
    fun replyResults(): Map<String, Pair<String, String?>> {
        val out = HashMap<String, Pair<String, String?>>()
        var after = ""
        repeat(10) {
            val (code, reply) = request("GET", "/replies?limit=100" + if (after.isNotEmpty()) "&after=" + enc(after) else "", null)
            refusal(code)?.let { throw InboxRefused(it) }
            val root = JSONObject(reply)
            val array = root.getJSONArray("replies")
            for (i in 0 until array.length()) {
                val r = array.getJSONObject(i)
                out[r.getString("id")] = r.getString("status") to r.optString("error").ifEmpty { null }
            }
            if (!root.optBoolean("more")) return out
            after = root.optString("cursor")
        }
        return out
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

    /** Why the inbox did not hand over what was asked, or null when it did. */
    private fun refusal(code: Int): String? = when (code) {
        200 -> null
        401 -> "The inbox did not accept the token. Check Settings."
        403 -> "This token cannot read the inbox. Use the phone token."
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

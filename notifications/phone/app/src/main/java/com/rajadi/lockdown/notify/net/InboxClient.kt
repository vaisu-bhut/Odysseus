package com.rajadi.lockdown.notify.net

import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.OutMessage
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed interface SendResult {
    data class Sent(val key: String) : SendResult
    /** The inbox said no; trying again will not help until something changes (token, text). */
    data class Rejected(val reason: String) : SendResult
    /** No signal, a timeout, or the server is busy: try again later. */
    data class RetryLater(val reason: String) : SendResult
}

/** Plain HTTPS, no Google services, so it works through Keeper's firewall. */
class InboxClient(private val config: InboxConfig) {

    fun send(message: OutMessage): SendResult {
        val body = JSONObject()
            .put("id", message.id)
            .put("text", message.text)
            .put("createdAt", message.createdAt)
            .toString()
        return try {
            val (code, reply) = request("POST", "/messages", body)
            when {
                code == 200 || code == 201 -> SendResult.Sent(JSONObject(reply).getJSONObject("message").getString("key"))
                code == 401 -> SendResult.Rejected("The inbox did not accept the token. Check Settings.")
                code == 403 -> SendResult.Rejected("This token cannot send. Use the phone token.")
                code == 408 || code == 429 || code >= 500 -> SendResult.RetryLater("The inbox is busy. Trying again soon.")
                else -> SendResult.Rejected(errorText(reply) ?: "Not accepted (error $code).")
            }
        } catch (e: IOException) {
            SendResult.RetryLater("Waiting for signal")
        } catch (e: JSONException) {
            SendResult.RetryLater("Unexpected reply from the inbox. Trying again soon.")
        }
    }

    /** Null when the inbox answers. Otherwise a short reason. */
    fun check(): String? = try {
        val (code, _) = request("GET", "/health", null)
        if (code == 200) null else "The address answered with error $code. Check it."
    } catch (e: IOException) {
        "Could not reach the inbox: ${e.javaClass.simpleName}"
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

    private fun errorText(reply: String): String? =
        runCatching { JSONObject(reply).optString("error").ifBlank { null } }.getOrNull()
}

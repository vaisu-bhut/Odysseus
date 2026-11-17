package com.rajadi.lockdown.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.ui.MainActivity
import java.util.TimeZone

/**
 * Phone notifications. Two channels, so each can be tuned in Android's settings:
 *   "Right away"  people on your list, direct messages, mentions, urgent words
 *   "Digest"      everything else, gathered into one notification at 12:00 and 18:00
 */
object Notifier {
    private const val NOW_CHANNEL = "now"
    private const val DIGEST_CHANNEL = "digest"
    private const val DIGEST_ID = 1
    private const val SHOW_AT_MOST = 3
    val DIGEST_HOURS = listOf(12, 18)
    const val EXTRA_OPEN = "open_message"

    private fun channels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(NOW_CHANNEL, "Right away", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "People on your list, direct messages, mentions and urgent words."
        })
        nm.createNotificationChannel(NotificationChannel(DIGEST_CHANNEL, "Digest", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Everything else, gathered at 12:00 and 18:00."
        })
    }

    private fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** One notification per "now" message (a few at most, then a summary). */
    fun announce(context: Context, messages: List<InMessage>) {
        if (messages.isEmpty()) return
        Incoming.markNotified(context, messages.map { it.key }.toSet())
        if (!allowed(context)) return
        channels(context)
        val nm = NotificationManagerCompat.from(context)
        val shown = messages.take(SHOW_AT_MOST)
        for (m in shown) {
            val notification = NotificationCompat.Builder(context, NOW_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_message)
                .setContentTitle("${label(m.platform)}: ${m.sender}")
                .setContentText(m.text.lineSequence().first())
                .setStyle(NotificationCompat.BigTextStyle().bigText(m.text))
                .setContentIntent(open(context, m.key))
                .setAutoCancel(true)
                .build()
            send(nm, m.key.hashCode(), notification)
        }
        val rest = messages.size - shown.size
        if (rest > 0) {
            val more = NotificationCompat.Builder(context, NOW_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_message)
                .setContentTitle(if (rest == 1) "1 more message" else "$rest more messages")
                .setContentIntent(open(context, null))
                .setAutoCancel(true)
                .build()
            send(nm, "more".hashCode(), more)
        }
    }

    /** At 12:00 and 18:00 (on the first check after), one quiet notification for what is waiting. */
    fun digestIfDue(context: Context, now: Long = System.currentTimeMillis()) {
        val slot = lastSlot(now)
        if (Incoming.lastDigestAt(context) >= slot) return
        val waiting = Incoming.unnotifiedLater(context)
        Incoming.digestSent(context, now)
        if (waiting.isEmpty()) return
        Incoming.markNotified(context, waiting.map { it.key }.toSet())
        if (!allowed(context)) return
        channels(context)
        val names = waiting.map { it.sender }.distinct()
        val who = names.take(3).joinToString(", ") + if (names.size > 3) " and others" else ""
        val notification = NotificationCompat.Builder(context, DIGEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_message)
            .setContentTitle(if (waiting.size == 1) "1 message waiting" else "${waiting.size} messages waiting")
            .setContentText("From $who")
            .setContentIntent(open(context, null))
            .setAutoCancel(true)
            .build()
        send(NotificationManagerCompat.from(context), DIGEST_ID, notification)
    }

    /** The most recent digest time at or before [now], in the phone's time zone. */
    fun lastSlot(now: Long): Long = DigestClock.lastSlot(now, DIGEST_HOURS, TimeZone.getDefault())

    fun label(platform: String) = when (platform) {
        "gmail" -> "Gmail"
        "slack" -> "Slack"
        "teams" -> "Teams"
        "telegram" -> "Telegram"
        "whatsapp" -> "WhatsApp"
        else -> platform.replaceFirstChar { it.uppercase() }
    }

    private fun open(context: Context, key: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .apply { key?.let { putExtra(EXTRA_OPEN, it) } }
        return PendingIntent.getActivity(context, key?.hashCode() ?: 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    @Suppress("MissingPermission") // checked in allowed()
    private fun send(nm: NotificationManagerCompat, id: Int, notification: android.app.Notification) {
        runCatching { nm.notify(id, notification) }
    }
}

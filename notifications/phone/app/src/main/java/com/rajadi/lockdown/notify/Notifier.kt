package com.rajadi.lockdown.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.service.notification.StatusBarNotification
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
 *
 * What is up is rebuilt from the stored messages after every change ([refresh]), so reading a
 * message or opening the Inbox takes its notification away, and the counts are always the real ones.
 */
object Notifier {
    private const val NOW_CHANNEL = "now"
    private const val DIGEST_CHANNEL = "digest"
    private const val DIGEST_ID = 1
    private const val MORE_ID = 2

    /** Each message's own notification: this id, tagged with the message key. */
    private const val MESSAGE_ID = 3
    val DIGEST_HOURS = listOf(12, 18)

    /** The message key to open; empty for the Inbox list. */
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

    /** Whether notifications can show at all. The Inbox tab says so when they cannot. */
    fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    /**
     * Rebuilds what is up from the stored messages: the newest unread right-away messages on their
     * own (at most 3), the rest counted in one summary, and the digest. [alert] are the messages
     * announced just now: only they get a notification of their own that was not up before, so one
     * swiped away does not come back. [digestDue] posts the digest; otherwise it is only kept up to date.
     */
    fun refresh(context: Context, alert: Set<String> = emptySet(), digestDue: Boolean = false) {
        if (!allowed(context)) return
        Incoming.ensureLoaded(context)
        channels(context)
        val nm = NotificationManagerCompat.from(context)
        val active = runCatching { context.getSystemService(NotificationManager::class.java).activeNotifications.toList() }
            .getOrDefault(emptyList())
        val showing = active.filter { it.id == MESSAGE_ID }.mapNotNull { it.tag }.toSet()
        // Left by an older version of the app (no tag, other ids): the plan below replaces them.
        active.filter { it.tag == null && it.id != MORE_ID && it.id != DIGEST_ID }.forEach { nm.cancel(it.id) }

        val plan = Shade.plan(Incoming.items.value, showing, alert)
        plan.cancel.forEach { nm.cancel(it, MESSAGE_ID) }
        plan.post.forEach { send(nm, it.key, MESSAGE_ID, single(context, it)) }
        when {
            plan.more.isEmpty() -> nm.cancel(MORE_ID)
            // Kept up to date while it is up; once swiped away it comes back only with something new.
            alert.isNotEmpty() || up(active, MORE_ID) != null -> update(nm, active, MORE_ID, more(context, plan.more))
        }
        when {
            plan.digest.isEmpty() -> nm.cancel(DIGEST_ID)
            digestDue || up(active, DIGEST_ID) != null ->
                update(nm, active, DIGEST_ID, digest(context, plan.digest), again = digestDue)
        }
    }

    private fun up(active: List<StatusBarNotification>, id: Int) = active.firstOrNull { it.tag == null && it.id == id }?.notification

    /** Posts [notification] unless the one up already says the same: posting again would only move its time. */
    private fun update(nm: NotificationManagerCompat, active: List<StatusBarNotification>, id: Int, notification: Notification, again: Boolean = false) {
        val current = up(active, id)
        if (!again && current != null && text(current) == text(notification)) return
        send(nm, null, id, notification)
    }

    private fun text(n: Notification) =
        n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() to n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** At 12:00 and 18:00 (or the first chance after), one quiet notification for everything still waiting. */
    fun digestIfDue(context: Context, now: Long = System.currentTimeMillis()) {
        // Only use up the slot when the digest can actually show.
        if (!allowed(context)) return
        if (Incoming.takeDigest(context, lastSlot(now), now)) refresh(context, digestDue = true)
    }

    /** The most recent digest time at or before [now], in the phone's time zone. */
    fun lastSlot(now: Long): Long = DigestClock.lastSlot(now, DIGEST_HOURS, TimeZone.getDefault())

    /** The next digest time after [now], in the phone's time zone. */
    fun nextSlot(now: Long): Long = DigestClock.nextSlot(now, DIGEST_HOURS, TimeZone.getDefault())

    fun label(platform: String) = when (platform) {
        "gmail" -> "Gmail"
        "slack" -> "Slack"
        "teams" -> "Teams"
        "telegram" -> "Telegram"
        "whatsapp" -> "WhatsApp"
        else -> platform.replaceFirstChar { it.uppercase() }
    }

    private fun single(context: Context, m: InMessage) = NotificationCompat.Builder(context, NOW_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_message)
        .setContentTitle("${label(m.platform)}: ${m.sender}")
        .setContentText(m.text.lineSequence().first())
        .setStyle(NotificationCompat.BigTextStyle().bigText(m.text))
        .setWhen(m.sentAt)
        .setShowWhen(true)
        .setContentIntent(open(context, m.key))
        .setAutoCancel(true)
        .build()

    private fun more(context: Context, rest: List<InMessage>) = NotificationCompat.Builder(context, NOW_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_message)
        .setContentTitle(if (rest.size == 1) "1 more message" else "${rest.size} more messages")
        .setContentText("From " + who(rest))
        .setContentIntent(open(context, null))
        // Rings when it first appears, not each time its count changes.
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .build()

    private fun digest(context: Context, waiting: List<InMessage>) = NotificationCompat.Builder(context, DIGEST_CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_message)
        .setContentTitle(if (waiting.size == 1) "1 message waiting" else "${waiting.size} messages waiting")
        .setContentText("From " + who(waiting))
        .setContentIntent(open(context, null))
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .build()

    private fun who(messages: List<InMessage>): String {
        val names = messages.map { it.sender }.distinct()
        return names.take(3).joinToString(", ") + if (names.size > 3) " and others" else ""
    }

    private fun open(context: Context, key: String?): PendingIntent {
        // SINGLE_TOP: an open app gets the tap in onNewIntent and keeps its half-written drafts,
        // instead of being closed and started again. The data tells each message's PendingIntent
        // apart, so a tap can never open another message.
        val intent = Intent(context, MainActivity::class.java)
            .setData(Uri.parse(if (key == null) "notify:inbox" else "notify:message/" + Uri.encode(key)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN, key ?: "")
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    @Suppress("MissingPermission") // checked in allowed()
    private fun send(nm: NotificationManagerCompat, tag: String?, id: Int, notification: Notification) {
        runCatching { nm.notify(tag, id, notification) }
    }
}

/** Which notifications should be up, worked out from the stored messages alone (unit-tested). */
internal object Shade {
    /** README: at most 3 message notifications at a time, then a summary. */
    const val AT_MOST = 3

    data class Plan(
        /** Unread right-away messages with a notification of their own, newest first. */
        val show: List<InMessage>,
        /** Of those, the ones to post now (not up yet). */
        val post: List<InMessage>,
        /** Keys whose notification goes: read, cleared, or pushed out by newer ones. */
        val cancel: Set<String>,
        /** Unread right-away messages without one of their own, counted in the summary. */
        val more: List<InMessage>,
        /** Unread digest messages counted at 12:00 or 18:00 and still waiting. */
        val digest: List<InMessage>,
    )

    /** [showing]: keys whose own notification is up now. [alert]: keys announced just now. */
    fun plan(messages: List<InMessage>, showing: Set<String>, alert: Set<String>): Plan {
        val waiting = messages.filter { it.priority == "now" && !it.seen && !it.cleared }.sortedByDescending { it.key }
        // Only a message announced just now gets a new notification of its own: one swiped away, or
        // pushed out by newer ones, is counted in the summary instead of coming back.
        val show = waiting.filter { it.key in showing || it.key in alert }.take(AT_MOST)
        val shown = show.map { it.key }.toSet()
        return Plan(
            show = show,
            post = show.filter { it.key !in showing },
            cancel = showing - shown,
            more = waiting.filter { it.key !in shown },
            digest = messages.filter { it.priority == "later" && it.notified && !it.seen && !it.cleared },
        )
    }
}

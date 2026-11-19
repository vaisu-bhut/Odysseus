package com.rajadi.lockdown.notify.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rajadi.lockdown.notify.Notifier
import com.rajadi.lockdown.notify.data.CheckStatus
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.data.Outbox
import com.rajadi.lockdown.notify.net.InboxBusy
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.net.InboxRefused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Checks the inbox for messages from Gmail, Slack and others. Runs every 15 minutes (Android's
 * minimum for background work) and right away when the app opens. "now" messages notify at once;
 * "later" ones wait for the digest (see [Notifier.digestIfDue]). Also picks up whether replies
 * were sent.
 */
class FetchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // One check at a time: the regular one, Check now and the reply check could overlap otherwise.
        checking.withLock { check(applicationContext) }
    }

    private fun check(ctx: Context): Result {
        val config = Config.load(ctx) ?: return Result.success()
        val client = InboxClient(config)
        return try {
            // Noted before reading: if the inbox address changes meanwhile, what was read belongs to the old inbox.
            val generation = Incoming.generation
            var cursor = Incoming.cursor(ctx)
            // Re-read the last two minutes each time, in case a message landed slightly out of order.
            var after = if (cursor.length >= 13) (cursor.take(13).toLong() - OVERLAP_MS).coerceAtLeast(0).toString().padStart(13, '0') else ""
            val fresh = mutableListOf<InMessage>()
            var complete = false
            for (page in 0 until MAX_PAGES) {
                // Replaced by a newer check (Check now, new settings): that one does the work.
                if (isStopped) return Result.success()
                val result = client.incoming(after)
                fresh += result.messages
                if (result.cursor > cursor) cursor = result.cursor
                if (!result.more) {
                    complete = true
                    break
                }
                after = result.cursor
            }
            if (isStopped) return Result.success()
            // Asked before anything is marked, so nothing counts as announced while notifications are off.
            val announced = Incoming.merge(ctx, generation, fresh, cursor, complete, announce = Notifier.allowed(ctx))
                ?: return Result.success()
            Notifier.refresh(ctx, alert = announced.map { it.key }.toSet())
            Notifier.digestIfDue(ctx)
            Outbox.giveUpWaiting(ctx, System.currentTimeMillis())
            val waiting = Outbox.repliesAwaitingResult(ctx)
            if (waiting.isNotEmpty() && Config.load(ctx) == config) Outbox.applyReplyResults(ctx, client.replyResults(waiting))
            CheckStatus.record(ctx, null)
            // The inbox is reachable: a send sitting out a long retry delay can go now.
            SendWorker.nudge(ctx)
            DigestWorker.schedule(ctx)
            Result.success()
        } catch (e: InboxBusy) {
            // Busy, unlike a refusal, is worth another try soon; the Inbox tab says so meanwhile.
            CheckStatus.record(ctx, e.message ?: "The inbox is busy. Trying again soon.")
            retryOrWait()
        } catch (e: InboxRefused) {
            // A wrong token never fixes itself: say so on the Inbox tab instead of showing an empty inbox.
            CheckStatus.record(ctx, e.message ?: "The inbox refused the check.")
            Result.success()
        } catch (e: IOException) {
            CheckStatus.record(ctx, "Waiting for signal")
            retryOrWait()
        } catch (e: JSONException) {
            CheckStatus.record(ctx, "Unexpected reply from the inbox. Check the address.")
            Result.success()
        }
    }

    /** The periodic check comes back anyway; a one-off check tries a couple more times. */
    private fun retryOrWait(): Result = if (tags.contains(TAG_NOW) && runAttemptCount < 3) Result.retry() else Result.success()

    companion object {
        private const val PERIODIC = "fetch-inbox-periodic"
        private const val NOW = "fetch-inbox-now"
        private const val REPLY_STATUS = "fetch-reply-status"
        private const val TAG_NOW = "fetch-now"
        private const val OVERLAP_MS = 120_000L
        private const val MAX_PAGES = 20

        /** Time for the messages service to send a reply before asking how it went. */
        private const val REPLY_DELAY_S = 150L

        private val checking = Mutex()

        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** The regular check. Safe to call often: an existing schedule is kept. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<FetchWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** One extra check now (the app opened, Check now, new settings). */
        fun checkSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<FetchWorker>().setConstraints(online).addTag(TAG_NOW).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
        }

        /**
         * A check a little after a reply went out, to show whether Slack or Gmail took it. Its own
         * slot, kept if one is booked: opening the app or Check now neither replaces it nor runs it early.
         */
        fun checkReplySoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<FetchWorker>()
                .setConstraints(online)
                .setInitialDelay(REPLY_DELAY_S, TimeUnit.SECONDS)
                .addTag(TAG_NOW)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(REPLY_STATUS, ExistingWorkPolicy.KEEP, request)
        }
    }
}

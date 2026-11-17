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
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.net.InboxRefused
import kotlinx.coroutines.Dispatchers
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
        val ctx = applicationContext
        val config = Config.load(ctx) ?: return@withContext Result.success()
        val client = InboxClient(config)
        try {
            val firstTime = !Incoming.fetchedOnce(ctx)
            var cursor = Incoming.cursor(ctx)
            // Re-read the last two minutes each time, in case a message landed slightly out of order.
            var after = if (cursor.length >= 13) (cursor.take(13).toLong() - OVERLAP_MS).coerceAtLeast(0).toString().padStart(13, '0') else ""
            val fresh = mutableListOf<InMessage>()
            for (page in 0 until 20) {
                val result = client.incoming(after)
                fresh += result.messages
                if (result.cursor > cursor) cursor = result.cursor
                if (!result.more) break
                after = result.cursor
            }
            val added = Incoming.merge(ctx, fresh, cursor)
            if (firstTime) {
                // First check after setup: show what is there, but do not ring for a month of old messages.
                Incoming.markNotified(ctx, added.map { it.key }.toSet())
                Incoming.digestSent(ctx, System.currentTimeMillis())
                Incoming.markFetched(ctx)
            } else {
                Notifier.announce(ctx, added.filter { it.priority == "now" })
                Notifier.digestIfDue(ctx)
            }
            if (Outbox.repliesAwaitingResult(ctx).isNotEmpty()) Outbox.applyReplyResults(ctx, client.replyResults())
            CheckStatus.record(ctx, null)
            Result.success()
        } catch (e: InboxRefused) {
            // A wrong token never fixes itself: say so on the Inbox tab instead of showing an empty inbox.
            CheckStatus.record(ctx, e.message ?: "The inbox refused the check.")
            Result.success()
        } catch (e: IOException) {
            // No signal. The periodic check comes back anyway; a one-off check tries a couple more times.
            CheckStatus.record(ctx, "Waiting for signal")
            if (tags.contains(TAG_NOW) && runAttemptCount < 3) Result.retry() else Result.success()
        } catch (e: JSONException) {
            CheckStatus.record(ctx, "Unexpected reply from the inbox. Check the address.")
            Result.success()
        }
    }

    companion object {
        private const val PERIODIC = "fetch-inbox-periodic"
        private const val NOW = "fetch-inbox-now"
        private const val TAG_NOW = "fetch-now"
        private const val OVERLAP_MS = 120_000L

        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** The regular check. Safe to call often: an existing schedule is kept. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<FetchWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** One extra check, now or after a short delay (for example after sending a reply). */
        fun checkSoon(context: Context, delaySeconds: Long = 0) {
            val request = OneTimeWorkRequestBuilder<FetchWorker>()
                .setConstraints(online)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .addTag(TAG_NOW)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
        }
    }
}

package com.rajadi.lockdown.notify.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.Outbox
import com.rajadi.lockdown.notify.data.Status
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.net.SendResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends the outbox (notes to the PC and replies) in order, one at a time. Runs only with a
 * network connection. When the signal drops it stops and Android runs it again later, waiting
 * longer each time (30 s, 1 min, 2 min, ... up to 5 hours). It survives restarts.
 */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        // Not set up yet: nothing to do. Saving the settings starts sending again.
        val config = Config.load(ctx) ?: return@withContext Result.success()
        val client = InboxClient(config)
        var sentReply = false
        while (true) {
            val next = Outbox.nextPending(ctx) ?: break
            // The last error stays visible while trying again, so the list can say why it is retrying.
            Outbox.update(ctx, next.id) { it.copy(status = Status.SENDING, attempts = it.attempts + 1) }
            when (val result = client.send(next)) {
                is SendResult.Sent -> {
                    Outbox.update(ctx, next.id) {
                        it.copy(status = Status.SENT, key = result.key, error = null, sentAt = System.currentTimeMillis(),
                            remoteStatus = if (it.kind == Kind.REPLY) "pending" else null)
                    }
                    if (next.kind == Kind.REPLY) sentReply = true
                }
                // Refused messages are set aside so they do not hold up the rest of the queue.
                is SendResult.Rejected -> Outbox.update(ctx, next.id) { it.copy(status = Status.FAILED, error = result.reason) }
                is SendResult.RetryLater -> {
                    Outbox.update(ctx, next.id) { it.copy(status = Status.QUEUED, error = result.reason) }
                    return@withContext Result.retry()
                }
            }
        }
        // Find out soon whether Slack or Gmail accepted the reply.
        if (sentReply) FetchWorker.checkSoon(ctx, delaySeconds = 150)
        Result.success()
    }

    companion object {
        private const val NAME = "send-outbox"

        /**
         * Starts a sending pass now (as soon as there is a connection). It replaces a pass that is
         * sitting out a retry delay, so something new never waits hours behind an old failure.
         * A pass cut short leaves its message in SENDING, which the new pass sends again; the
         * inbox ignores the repeat.
         */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<SendWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}

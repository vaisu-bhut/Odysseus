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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends the outbox (notes to the PC and replies) in order, one at a time. Runs only with a
 * network connection. When the signal drops it stops and Android runs it again later, waiting
 * longer each time (30 s, 1 min, 2 min, ... up to 5 hours). It survives restarts, and opening the
 * app or a check that gets through starts it again sooner ([nudge]).
 */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // One pass at a time. A pass that replaces another (see [enqueue]) waits here until the old
        // one has noticed it was stopped, so the two never write over each other's results.
        pass.withLock { sendAll(applicationContext) }
    }

    private fun sendAll(ctx: Context): Result {
        // Not set up yet: nothing to do. Saving the settings starts sending again.
        val config = Config.load(ctx) ?: return Result.success()
        val client = InboxClient(config)
        var sentReply = false
        while (!isStopped) {
            // New address or token: the pass started by saving them takes over with those.
            if (Config.load(ctx) != config) break
            val next = Outbox.claimNext(ctx) ?: break
            val result = client.send(next)
            // Stopped meanwhile: the message stays SENDING and the pass that replaced this one sends
            // it again (the inbox ignores the repeat). Writing now could undo what that pass finds.
            if (isStopped) break
            val written = Outbox.settle(ctx, next.id, next.attempts) {
                when (result) {
                    is SendResult.Sent -> it.copy(
                        status = Status.SENT, key = result.key, error = null, sentAt = System.currentTimeMillis(),
                        remoteStatus = if (it.kind == Kind.REPLY) "pending" else null,
                    )
                    // Refused messages are set aside so they do not hold up the rest of the queue.
                    is SendResult.Rejected -> it.copy(status = Status.FAILED, error = result.reason)
                    is SendResult.RetryLater -> it.copy(status = Status.QUEUED, error = result.reason)
                }
            }
            if (result is SendResult.RetryLater) return Result.retry()
            if (written && result is SendResult.Sent && next.kind == Kind.REPLY) sentReply = true
        }
        // Find out soon whether Slack or Gmail accepted the reply.
        if (sentReply) FetchWorker.checkReplySoon(ctx)
        return Result.success()
    }

    companion object {
        private const val NAME = "send-outbox"
        private const val NUDGE_EVERY_MS = 60_000L

        /** Process-wide, so a replacing pass waits for the one it replaced (see [doWork]). */
        private val pass = Mutex()

        @Volatile
        private var lastNudge = 0L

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

        /**
         * Sends what is waiting now instead of after a retry delay that can grow to 5 hours: when
         * the app is opened, or a check got through. At most once a minute, and never over a pass
         * that is sending right now (it goes through the whole queue anyway).
         */
        fun nudge(context: Context, now: Long = System.currentTimeMillis()) {
            if (pass.isLocked || now - lastNudge < NUDGE_EVERY_MS || !Outbox.hasPending(context)) return
            lastNudge = now
            enqueue(context)
        }
    }
}

package com.rajadi.lockdown.notify.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rajadi.lockdown.notify.Notifier
import com.rajadi.lockdown.notify.data.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Shows the 12:00 and 18:00 digest on time from the messages already on the phone, so it needs no
 * signal. (Each check also shows it if it is late, for example after the phone was off.) Each run
 * books the next one.
 */
class DigestWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (Config.load(ctx) != null) Notifier.digestIfDue(ctx)
        // This run is done, so it can be replaced: KEEP would see it still running and book nothing.
        book(ctx, ExistingWorkPolicy.REPLACE)
        Result.success()
    }

    companion object {
        private const val NAME = "digest"

        /** Books the next digest unless one is booked already. Safe to call often. */
        fun schedule(context: Context) = book(context, ExistingWorkPolicy.KEEP)

        private fun book(context: Context, policy: ExistingWorkPolicy) {
            val now = System.currentTimeMillis()
            // No network needed: the digest is about messages already on the phone.
            val request = OneTimeWorkRequestBuilder<DigestWorker>()
                .setInitialDelay(Notifier.nextSlot(now) - now, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NAME, policy, request)
        }
    }
}

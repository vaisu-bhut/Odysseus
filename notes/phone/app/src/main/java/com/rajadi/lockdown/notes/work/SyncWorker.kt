package com.rajadi.lockdown.notes.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rajadi.lockdown.notes.data.Config
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NoteLogic
import com.rajadi.lockdown.notes.data.Notes
import com.rajadi.lockdown.notes.data.SyncStatus
import com.rajadi.lockdown.notes.net.NotesClient
import com.rajadi.lockdown.notes.net.SyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends every change to the notes service, oldest first: a voice note's recording, then the note.
 * Runs only with a network connection. When the signal drops it stops, and Android runs it again
 * later, waiting longer each time (30 s, 1 min, 2 min, ... up to 5 hours). It survives restarts.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        // Not set up yet: nothing to do. Saving the settings starts syncing.
        val config = Config.load(ctx) ?: return@withContext Result.success()
        val client = NotesClient(config)
        Notes.ensureLoaded(ctx)
        fun retry(reason: String): Result {
            SyncStatus.record(ctx, reason)
            return Result.retry()
        }
        repeat(MAX_PER_RUN) {
            val next = NoteLogic.nextToSync(Notes.items.value) ?: run {
                SyncStatus.record(ctx, null)
                return@withContext Result.success()
            }
            if (next.kind == NoteKind.VOICE && !next.deleted && !next.audioUploaded) {
                val file = Notes.audioFile(ctx, next.id)
                if (!file.exists()) {
                    Notes.setError(ctx, next.id, "The recording is missing on this phone.")
                    return@repeat
                }
                when (val r = client.uploadAudio(next, file)) {
                    SyncResult.Done -> Notes.markUploaded(ctx, next.id)
                    is SyncResult.Rejected -> {
                        Notes.setError(ctx, next.id, r.reason)
                        return@repeat
                    }
                    is SyncResult.RetryLater -> return@withContext retry(r.reason)
                }
            }
            // Read it again: it may have been edited while the recording was uploading.
            val current = Notes.get(ctx, next.id) ?: return@repeat
            when (val r = client.put(current)) {
                SyncResult.Done -> Notes.markSynced(ctx, current.id, current.version)
                is SyncResult.Rejected -> Notes.setError(ctx, current.id, r.reason)
                is SyncResult.RetryLater -> {
                    if (r.reupload) Notes.markNotUploaded(ctx, current.id)
                    return@withContext retry(r.reason)
                }
            }
        }
        // More than one run's worth (a long time offline): carry on in a later run.
        if (NoteLogic.nextToSync(Notes.items.value) != null) Result.retry() else Result.success()
    }

    companion object {
        private const val NAME = "sync-notes"
        private const val MAX_PER_RUN = 200

        /**
         * Starts a sync as soon as there is a connection. It replaces one that is sitting out a
         * retry delay, so a new note never waits hours behind an old failure. A run cut short just
         * sends its note again; the server keeps the newest version, so repeats are harmless.
         */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}

package com.rajadi.lockdown.notes.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rajadi.lockdown.notes.data.Config
import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NoteLogic
import com.rajadi.lockdown.notes.data.Notes
import com.rajadi.lockdown.notes.data.NotesConfig
import com.rajadi.lockdown.notes.data.SyncStatus
import com.rajadi.lockdown.notes.net.NotesClient
import com.rajadi.lockdown.notes.net.SyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Sends every change to the notes service, oldest first: a voice note's recording, then the note.
 * Runs only with a network connection. A note that has to wait is skipped for the rest of the run,
 * so the others still go. When the service cannot be reached at all it stops, and Android runs it
 * again later, waiting longer each time (30 s, 1 min, 2 min, ... up to 5 hours). It survives restarts.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = coroutineScope {
        val ctx = applicationContext
        try {
            // Not set up yet: nothing to do. Saving the settings starts syncing.
            val config = Config.load(ctx) ?: return@coroutineScope Result.success()
            val client = NotesClient(config)
            // Stopped (replaced by a newer run, or the signal went): the request in flight is closed
            // too, so an old run never keeps sending beside the new one with an old address or token.
            val stopper = launch {
                try {
                    awaitCancellation()
                } finally {
                    client.stop()
                }
            }
            try {
                withContext(Dispatchers.IO) { syncAll(ctx, config, client) }
            } finally {
                stopper.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never fail for good: Android would not run it again until the next change.
            SyncStatus.record(ctx, "Something went wrong while syncing. Trying again soon.")
            Result.retry()
        }
    }

    /** Every waiting change, oldest first, up to [MAX_PER_RUN]. */
    private fun syncAll(ctx: Context, config: NotesConfig, client: NotesClient): Result {
        Notes.ensureLoaded(ctx)
        // Told to try later: skipped for the rest of this run, so one stuck note holds up no other.
        val later = mutableSetOf<String>()
        var why: String? = null
        var inARow = 0
        repeat(MAX_PER_RUN) {
            if (isStopped) return Result.retry()
            val next = NoteLogic.nextToSync(Notes.items.value, later) ?: return finish(ctx, why)
            val wait = sendOne(ctx, config, client, next)
            if (wait == null) {
                inARow = 0
            } else {
                later += next.id
                why = wait.reason
                // Several in a row could not get through: no signal, or the service is down. Stop for now.
                if (!wait.onlyThis && ++inARow >= STOP_AFTER) return finish(ctx, why)
            }
        }
        if (isStopped) return Result.retry()
        if (NoteLogic.nextToSync(Notes.items.value, later) == null) return finish(ctx, why)
        // A full run and still more to send (a long time offline): the next run starts straight after.
        SyncStatus.record(ctx, why)
        enqueueNext(ctx)
        return Result.success()
    }

    private fun finish(ctx: Context, why: String?): Result {
        SyncStatus.record(ctx, why)
        return if (why == null) Result.success() else Result.retry()
    }

    /**
     * Sends one note, its recording first. Null when that is settled (on the server, or refused);
     * otherwise why it has to wait.
     */
    private fun sendOne(ctx: Context, config: NotesConfig, client: NotesClient, next: Note): SyncResult.RetryLater? {
        if (next.kind == NoteKind.VOICE && !next.deleted && !next.audioUploaded && !Notes.audioFile(ctx, next.id).exists()) {
            Notes.setError(ctx, config, next.id, next.version, "The recording is missing on this phone.")
            return null
        }
        // Written down before anything goes out: a delete from now on reaches the server too.
        var note = Notes.markSent(ctx, next.id) ?: return null
        if (note.kind == NoteKind.VOICE && !note.deleted && !note.audioUploaded) {
            when (val r = client.uploadAudio(note, Notes.audioFile(ctx, note.id))) {
                is SyncResult.Rejected -> {
                    Notes.setError(ctx, config, note.id, note.version, r.reason)
                    return null
                }
                is SyncResult.RetryLater -> return r
                else -> {
                    Notes.markUploaded(ctx, config, note.id)
                    // Deleted here while it uploaded: a tombstone deletes the recording in storage too.
                    Notes.tombstoneIfGone(ctx, note)
                }
            }
            // Stopped between the recording and the note: the next run sends the note.
            if (isStopped) return null
            // Read it again: it may have been edited, or deleted, while the recording was uploading.
            note = Notes.get(ctx, note.id) ?: return null
        }
        when (val r = client.put(note)) {
            SyncResult.Done -> {
                Notes.markSynced(ctx, config, note.id, note.version)
                // Deleted here while it was on its way: a tombstone makes the server delete it after all.
                Notes.tombstoneIfGone(ctx, note)
            }
            is SyncResult.Newer -> Notes.overtake(ctx, config, r.server)
            is SyncResult.Rejected -> Notes.setError(ctx, config, note.id, note.version, r.reason)
            is SyncResult.RetryLater -> {
                if (r.reupload) Notes.markNotUploaded(ctx, note.id)
                return r
            }
        }
        return null
    }

    companion object {
        private const val NAME = "sync-notes"
        private const val MAX_PER_RUN = 200

        /** This many notes in a row that cannot reach the service end the run. */
        private const val STOP_AFTER = 3

        /**
         * Starts a sync as soon as there is a connection. It replaces one that is sitting out a
         * retry delay, so a new note never waits hours behind an old failure, and stops one that is
         * running. A run cut short just sends its note again; the server keeps the newest version,
         * so repeats are harmless.
         */
        fun enqueue(context: Context) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request())
        }

        /** The next batch, queued behind the run that is ending, so it starts at once and not after a retry delay. */
        private fun enqueueNext(context: Context) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
        }

        private fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
    }
}

package com.rajadi.lockdown.notes.audio

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File

/**
 * Records a voice note as AAC in an .m4a file: mono, 44.1 kHz, 64 kbit/s, about 0.5 MB a minute.
 * Clear speech, small files. A recording stops by itself after [MAX_MS], or at [MAX_BYTES].
 */
class Recorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var startedAt = 0L
    private var target: File? = null
    private var limitReached = false
    private var failed = false

    val recording: Boolean get() = recorder != null
    val elapsedMs: Long get() = if (recorder != null) minOf(SystemClock.elapsedRealtime() - startedAt, MAX_MS) else 0

    /**
     * False when the microphone could not be used (no permission, or another app holds it).
     * [onLimit]: it stopped by itself at the time or size limit. [onError]: Android could not carry
     * on (storage ran out, or the microphone was taken); [stop] then keeps what was recorded.
     */
    fun start(file: File, onLimit: () -> Unit, onError: () -> Unit): Boolean {
        cancel()
        file.parentFile?.mkdirs()
        val r = MediaRecorder(context)
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44_100)
            r.setAudioEncodingBitRate(64_000)
            r.setMaxDuration(MAX_MS.toInt())
            // Far more than 10 minutes take: it only keeps a recording from filling the phone.
            r.setMaxFileSize(MAX_BYTES)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
                    what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                ) {
                    limitReached = true
                    onLimit()
                }
            }
            r.setOnErrorListener { _, _, _ ->
                failed = true
                onError()
            }
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            target = file
            limitReached = false
            failed = false
            startedAt = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            r.release()
            file.delete()
            false
        }
    }

    /** The recording's length, or null if nothing usable was recorded (too short, or cut off unplayable). */
    fun stop(): Long? {
        val r = recorder ?: return null
        val length = elapsedMs
        recorder = null
        val file = target
        val stoppedCleanly = try {
            r.stop()
            true
        } catch (e: RuntimeException) {
            // Android had stopped it already: at a limit, after an error, or straight after starting.
            false
        } finally {
            r.release()
        }
        return when {
            stoppedCleanly && !failed -> length
            file == null -> null
            // After an error, or when stopping failed, what Android finished is kept if it plays.
            else -> playableMs(file) ?: if (limitReached && !failed && file.length() > 0) {
                // Finished at the limit but not readable here: keep it anyway, as before.
                length
            } else {
                // Stopped straight after starting (Android keeps no audio), or cut off: nothing to save.
                file.delete()
                null
            }
        }
    }

    fun cancel() {
        val r = recorder ?: return
        recorder = null
        runCatching { r.stop() }
        r.release()
        target?.delete()
    }

    /** How long a finished file plays, or null when it cannot be played (cut off before Android finished it). */
    private fun playableMs(file: File): Long? {
        if (file.length() == 0L) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    companion object {
        const val MAX_MS = 10 * 60 * 1000L

        /** A recording also stops by itself at this size, like at [MAX_MS]; 10 minutes take about 5 MB. */
        const val MAX_BYTES = 12L * 1024 * 1024

        /** With less free space than this a recording is refused before it starts, so it cannot fail half-way. */
        const val MIN_FREE_BYTES = 10L * 1024 * 1024

        /** Room on the phone to record into [file]. */
        fun hasRoom(file: File): Boolean = (file.parentFile ?: file).usableSpace >= MIN_FREE_BYTES
    }
}

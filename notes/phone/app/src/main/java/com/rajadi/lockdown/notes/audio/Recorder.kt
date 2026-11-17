package com.rajadi.lockdown.notes.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.File

/**
 * Records a voice note as AAC in an .m4a file: mono, 44.1 kHz, 64 kbit/s, about 0.5 MB a minute.
 * Clear speech, small files. A recording stops by itself after [MAX_MS].
 */
class Recorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var startedAt = 0L
    private var target: File? = null
    private var limitReached = false

    val recording: Boolean get() = recorder != null
    val elapsedMs: Long get() = if (recorder != null) minOf(SystemClock.elapsedRealtime() - startedAt, MAX_MS) else 0

    /** False when the microphone could not be used (no permission, or another app holds it). */
    fun start(file: File, onLimit: () -> Unit): Boolean {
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
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    limitReached = true
                    onLimit()
                }
            }
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            target = file
            limitReached = false
            startedAt = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            r.release()
            file.delete()
            false
        }
    }

    /** The recording's length, or null if nothing usable was recorded (it was too short). */
    fun stop(): Long? {
        val r = recorder ?: return null
        val length = elapsedMs
        recorder = null
        return try {
            r.stop()
            length
        } catch (e: RuntimeException) {
            val file = target
            if (limitReached && file != null && file.length() > 0) {
                // Android had already stopped and finished the file at the 10-minute limit: keep it.
                length
            } else {
                // Stopped straight after starting: Android keeps no audio. Nothing to save.
                file?.delete()
                null
            }
        } finally {
            r.release()
        }
    }

    fun cancel() {
        val r = recorder ?: return
        recorder = null
        runCatching { r.stop() }
        r.release()
        target?.delete()
    }

    companion object {
        const val MAX_MS = 10 * 60 * 1000L
    }
}

package com.rajadi.lockdown.notes.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/** Plays one recording at a time from the phone's own copy; no internet needed. */
class Player {
    private var player: MediaPlayer? = null

    val playing: Boolean get() = player?.isPlaying == true
    val positionMs: Long get() = player?.currentPosition?.toLong() ?: 0

    /** False when the file cannot be played. [onDone] runs when it reaches the end. */
    fun play(file: File, onDone: () -> Unit): Boolean {
        stop()
        val p = MediaPlayer()
        return try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            p.setDataSource(file.absolutePath)
            p.setOnCompletionListener {
                stop()
                onDone()
            }
            p.prepare()
            p.start()
            player = p
            true
        } catch (e: Exception) {
            p.release()
            false
        }
    }

    /** Holds the place; [resume] carries on from it. */
    fun pause() {
        runCatching { player?.takeIf { it.isPlaying }?.pause() }
    }

    /** False when there is nothing paused to carry on with. */
    fun resume(): Boolean {
        val p = player ?: return false
        return runCatching { p.start() }.isSuccess
    }

    fun stop() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        p.release()
    }
}

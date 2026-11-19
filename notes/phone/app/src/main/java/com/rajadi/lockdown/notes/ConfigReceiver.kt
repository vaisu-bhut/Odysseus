package com.rajadi.lockdown.notes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.notes.data.Config
import com.rajadi.lockdown.notes.data.Notes
import com.rajadi.lockdown.notes.work.SyncWorker

/**
 * Sets the notes address and token from a connected PC, so the long token never has to be typed
 * on the phone. Only adb's shell can send this (the manifest requires DUMP).
 *
 *   adb shell am broadcast -a com.rajadi.lockdown.notes.action.CONFIGURE \
 *       -n com.rajadi.lockdown.notes/.ConfigReceiver --es url https://... --es token ...
 */
class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val url = intent.getStringExtra("url").orEmpty()
        val token = intent.getStringExtra("token").orEmpty()
        val problem = Config.problemWith(url, token)
        if (problem != null) {
            resultData = "not saved: $problem"
            return
        }
        // A different notes service has none of the notes yet: every note goes to it again.
        if (Config.save(context, url, token)) Notes.forNewServer(context)
        Notes.clearErrors(context)
        SyncWorker.enqueue(context)
        resultData = "saved"
    }

    companion object {
        const val ACTION = "com.rajadi.lockdown.notes.action.CONFIGURE"
    }
}

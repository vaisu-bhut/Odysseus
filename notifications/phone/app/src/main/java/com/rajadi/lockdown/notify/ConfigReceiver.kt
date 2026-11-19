package com.rajadi.lockdown.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.work.DigestWorker
import com.rajadi.lockdown.notify.work.FetchWorker
import com.rajadi.lockdown.notify.work.SendWorker

/**
 * Sets the inbox address and token from a connected PC, so the long token never has to be
 * typed on the phone. Only adb's shell can send this (the manifest requires DUMP).
 *
 *   adb shell am broadcast -a com.rajadi.lockdown.notify.action.CONFIGURE \
 *       -n com.rajadi.lockdown.notify/.ConfigReceiver --es url 'https://...' --es token '...'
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
        // Same steps as Save in the app's Settings. An open app follows through Config.observe.
        Config.save(context, url, token)
        SendWorker.enqueue(context)
        FetchWorker.schedule(context)
        FetchWorker.checkSoon(context)
        DigestWorker.schedule(context)
        // A new address drops the old inbox's messages, and with them their notifications.
        Notifier.refresh(context)
        resultData = "saved"
    }

    companion object {
        const val ACTION = "com.rajadi.lockdown.notify.action.CONFIGURE"
    }
}

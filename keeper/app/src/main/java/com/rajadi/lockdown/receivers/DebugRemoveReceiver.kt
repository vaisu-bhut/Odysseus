package com.rajadi.lockdown.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.policy.PolicyStore

/**
 * Escape hatch for testing, in case the Admin PIN is forgotten. Works only while debugMode is
 * true, and only from a connected PC: the manifest requires the sender to hold DUMP, which
 * adb's shell has and normal apps cannot get.
 *
 *   adb shell am broadcast -a com.rajadi.lockdown.action.REMOVE_LOCKDOWN -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver
 */
class DebugRemoveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        if (!PolicyStore.get(context).debugMode) return
        // Removal can outlast a broadcast's time limit, so it runs on Keeper's worker without holding the broadcast.
        Keeper.removeAsync(context) { }
    }

    companion object {
        const val ACTION = "com.rajadi.lockdown.action.REMOVE_LOCKDOWN"
    }
}

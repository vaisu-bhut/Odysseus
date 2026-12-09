package com.odysseus.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.odysseus.Odysseus
import com.odysseus.policy.PolicyStore

/**
 * The testing escape hatch: unlocks the phone without erasing it. It works only while debugMode is
 * true, which is for testing; on the real phone the reset PIN is the only way out. The manifest
 * requires the sender to hold DUMP: adb's shell has it, apps installed later cannot get it. The
 * policy read here never throws (PolicyStore falls back), so this still works when policy.json is broken.
 *
 *   adb shell am broadcast -a com.odysseus.action.UNLOCK_PHONE -n com.odysseus/.receivers.DebugRemoveReceiver
 */
class DebugRemoveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!PolicyStore.get(context).debugMode) return
        // Removal can outlast a broadcast's time limit, so it runs on Odysseus's worker without holding the broadcast.
        if (intent.action == ACTION) Odysseus.unlockAsync(context)
    }

    companion object {
        const val ACTION = "com.odysseus.action.UNLOCK_PHONE"
    }
}

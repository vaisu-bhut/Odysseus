package com.odysseus.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.odysseus.Odysseus
import com.odysseus.breaks.Breaks

/**
 * Re-applies the whole policy after every restart and after Odysseus itself is updated. A restart
 * ends every break. The pass runs on Odysseus's worker thread; the broadcast is not held open for
 * it, since a full pass can take longer than Android allows a boot broadcast.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Breaks.clear(context)
                Odysseus.applyAsync(context, "boot")
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> Odysseus.applyAsync(context, "Odysseus updated")
        }
    }
}

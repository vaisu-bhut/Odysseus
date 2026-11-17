package com.rajadi.lockdown.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.Keeper

/**
 * Re-applies the whole policy after every restart and after Keeper itself is updated.
 * The pass runs on Keeper's worker thread. The broadcast is not held open for it: a full pass
 * can take longer than Android allows a boot broadcast, and Keeper's home screen keeps the
 * process alive anyway.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> Keeper.applyAsync(context, "boot")
            Intent.ACTION_MY_PACKAGE_REPLACED -> Keeper.applyAsync(context, "Keeper updated")
        }
    }
}

package com.rajadi.lockdown.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.policy.BluetoothMode
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.radios.BluetoothGuard
import com.rajadi.lockdown.state.KeeperState

/**
 * Testing commands from a connected PC. They work only while debugMode is true, and only from
 * adb: the manifest requires the sender to hold DUMP, which adb's shell has and apps cannot get.
 *
 * Escape hatch, in case the Admin PIN is forgotten:
 *   adb shell am broadcast -a com.rajadi.lockdown.action.REMOVE_LOCKDOWN -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver
 *
 * Pretend an unknown Bluetooth device just connected (to test the safe list without one):
 *   adb shell am broadcast -a com.rajadi.lockdown.action.TEST_UNKNOWN_BLUETOOTH -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver
 */
class DebugRemoveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val policy = PolicyStore.get(context)
        if (!policy.debugMode) return
        when (intent.action) {
            // Removal can outlast a broadcast's time limit, so it runs on Keeper's worker without holding the broadcast.
            ACTION -> Keeper.removeAsync(context) { }
            ACTION_TEST_BLUETOOTH -> {
                val state = KeeperState(context)
                if (policy.radios.bluetooth == BluetoothMode.SAFE_LIST && state.locked) {
                    BluetoothGuard.block(context, state, "Test device (00:11:22:33:44:55) tried to connect (test from adb)")
                }
            }
        }
    }

    companion object {
        const val ACTION = "com.rajadi.lockdown.action.REMOVE_LOCKDOWN"
        const val ACTION_TEST_BLUETOOTH = "com.rajadi.lockdown.action.TEST_UNKNOWN_BLUETOOTH"
    }
}

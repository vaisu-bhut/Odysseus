package com.rajadi.lockdown.receivers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.state.KeeperState

/**
 * Closes Admin's maintenance windows (installs, USB transfer, joining Wi-Fi, pairing Bluetooth...)
 * when their time is up, by re-applying the policy. Not exported: only Keeper's own alarm and
 * Android's clock broadcasts reach it. A clock set back to before a window opened closes that
 * window, so a clock change starts a pass while any window is stored. The home screen also
 * re-applies when it sees a window past its time, in case the alarm is late.
 */
class WindowCloseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED ->
                if (KeeperState(context).hasStoredWindow()) Keeper.applyAsync(context, "clock changed")
            else -> Keeper.applyAsync(context, "maintenance window closed")
        }
    }

    companion object {
        /** Sets the alarm for the next window to close, or clears it when none is open. */
        fun schedule(context: Context, state: KeeperState) {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val intent = PendingIntent.getBroadcast(
                context, 0, Intent(context, WindowCloseReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val at = state.nextClosing()
            if (at == 0L) {
                alarms.cancel(intent)
                return
            }
            val time = maxOf(at, System.currentTimeMillis()) + 1_000L
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent)
            } else {
                // Without exact alarms Android may run this up to several minutes late; the home
                // screen also closes a window that is past its time as soon as it is shown.
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent)
            }
        }
    }
}

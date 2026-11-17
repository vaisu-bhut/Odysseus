package com.rajadi.lockdown.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * Keeper's device admin. Made device owner once from a PC:
 *   adb shell dpm set-device-owner com.rajadi.lockdown/.admin.KeeperAdminReceiver
 * Nothing is locked at that point. Locking starts when "Lock this phone" is pressed in Keeper.
 */
class KeeperAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun component(context: Context): ComponentName =
            ComponentName(context.applicationContext, KeeperAdminReceiver::class.java)
    }
}

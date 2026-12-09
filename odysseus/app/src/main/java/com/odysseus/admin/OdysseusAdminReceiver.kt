package com.odysseus.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * Odysseus's device admin. Made device owner once from a PC:
 *   adb shell dpm set-device-owner com.odysseus/.admin.OdysseusAdminReceiver
 * Nothing is locked at that point. Locking starts when "Lock this phone" is pressed in Odysseus.
 */
class OdysseusAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun component(context: Context): ComponentName =
            ComponentName(context.applicationContext, OdysseusAdminReceiver::class.java)
    }
}

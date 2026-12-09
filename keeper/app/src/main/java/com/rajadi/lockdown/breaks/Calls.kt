package com.rajadi.lockdown.breaks

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telecom.TelecomManager

/** Whether a call is ringing or going on: a phone call, or a call in WhatsApp, Teams, Slack, Zoom or Meet. */
object Calls {
    private val CALL_MODES = setOf(
        AudioManager.MODE_RINGTONE,
        AudioManager.MODE_IN_CALL,
        AudioManager.MODE_IN_COMMUNICATION,
        AudioManager.MODE_CALL_SCREENING,
        AudioManager.MODE_CALL_REDIRECT,
        AudioManager.MODE_COMMUNICATION_REDIRECT,
    )

    /**
     * Internet calls switch Android's audio into "communication" mode while they run; phone calls
     * use "in call". Apps that hand their calls to Android (most do, so the call shows on a car's
     * screen) also count while ringing. Reading that needs the phone-state permission, which
     * Keeper gives itself as device owner.
     */
    fun active(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio != null && audio.mode in CALL_MODES) return true
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return false
        val telecom = context.getSystemService(TelecomManager::class.java) ?: return false
        return runCatching { telecom.isInCall }.getOrDefault(false)
    }
}

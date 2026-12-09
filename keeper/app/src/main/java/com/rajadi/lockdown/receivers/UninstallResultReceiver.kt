package com.rajadi.lockdown.receivers

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.rajadi.lockdown.admin.KeeperAdminReceiver

/**
 * Hears how uninstalling a blocked app went. If Android did not remove it, the app is hidden
 * instead (it is already paused), so it still cannot open. Not exported: only Android's package
 * installer, through Keeper's own pending intent, reaches it.
 */
class UninstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE) ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_SUCCESS) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        runCatching { dpm.setApplicationHidden(KeeperAdminReceiver.component(context), pkg, true) }
    }

    companion object {
        const val EXTRA_PACKAGE = "com.rajadi.lockdown.extra.PACKAGE"
    }
}

package com.rajadi.lockdown

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import com.rajadi.lockdown.admin.KeeperAdminReceiver
import com.rajadi.lockdown.enforce.LastPass
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.radios.BluetoothGuard
import com.rajadi.lockdown.state.KeeperState

class KeeperApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Keeper is the home screen, so its process is almost always alive. Any app that
        // appears (a system update, an install while installs were allowed) or is switched on
        // later is checked against the policy straight away. Boot and opening Keeper's home also
        // re-check.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        // Nothing here may crash: a crash at start-up would also take down the home screen and
        // the adb escape hatch (they all live in this process).
        runCatching {
            registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val pkg = intent.data?.schemeSpecificPart ?: "unknown"
                        // A new or updated app on the blocklist is removed straight away, before the full pass.
                        if (intent.action != Intent.ACTION_PACKAGE_CHANGED) Keeper.guardAsync(context, pkg)
                        if (intent.action == Intent.ACTION_PACKAGE_CHANGED && !runCatching { changeNeedsPass(pkg, intent) }.getOrDefault(false)) return
                        Keeper.applyAsync(context, "package change: $pkg")
                    }
                },
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )
        }
        // Bluetooth safe list: anything that connects or pairs without being on it switches Bluetooth off.
        runCatching { BluetoothGuard.register(this) }
    }

    /**
     * PACKAGE_CHANGED (an app, or one of its screens, switched on or off) is frequent: Google Play
     * services alone sends it many times a day. It starts a pass only when it can give an app
     * Keeper does not keep a way in: the package is not on the keep list, not already hidden or
     * suspended, and was switched on as a whole or now has an app icon or a home screen.
     * Keeper's own passes cannot start one: hiding sends PACKAGE_REMOVED and suspending
     * PACKAGES_SUSPENDED, Keeper never switches components on or off, and a package it has hidden
     * or suspended is skipped here anyway.
     */
    private fun changeNeedsPass(pkg: String, intent: Intent): Boolean {
        if (pkg == packageName || !KeeperState(this).locked) return false
        if (pkg in LastPass.kept || pkg in PolicyStore.get(this).keepEnabled) return false
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val admin = KeeperAdminReceiver.component(this)
        if (dpm.isApplicationHidden(admin, pkg) || dpm.isPackageSuspended(admin, pkg)) return false
        val wholeApp = intent.getStringArrayExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST)?.contains(pkg) == true
        val enabled = runCatching {
            packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).enabled
        }.getOrDefault(false)
        return (wholeApp && enabled) || hasScreen(pkg, Intent.CATEGORY_LAUNCHER) || hasScreen(pkg, Intent.CATEGORY_HOME)
    }

    private fun hasScreen(pkg: String, category: String): Boolean =
        packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(category).setPackage(pkg),
            PackageManager.ResolveInfoFlags.of(0),
        ).isNotEmpty()
}

package com.odysseus

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import com.odysseus.admin.OdysseusAdminReceiver
import com.odysseus.policy.PolicyStore
import com.odysseus.state.OdysseusState

class OdysseusApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Odysseus is the home screen, so its process is almost always alive. An app that is
        // installed, updated, uninstalled or switched on or off is checked against the policy
        // straight away: a blocked app is removed, a Samsung app comes back when its replacement
        // goes, and the list of apps with breaks stays current. Boot and the home screen re-check too.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            // Only a real uninstall. Hiding an app sends PACKAGE_REMOVED, never this.
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addDataScheme("package")
        }
        // Nothing here may crash: a crash at start-up would also take down the home screen and
        // the adb escape hatch (they all live in this process).
        runCatching {
            registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val pkg = intent.data?.schemeSpecificPart ?: "unknown"
                        when (intent.action) {
                            // A new or updated app on the blocklist is removed straight away, before the full pass.
                            Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED -> Odysseus.guardAsync(context, pkg)
                            Intent.ACTION_PACKAGE_CHANGED -> if (!runCatching { changeNeedsPass(pkg, intent) }.getOrDefault(false)) return
                        }
                        Odysseus.applyAsync(context, "package change: $pkg")
                    }
                },
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    /**
     * PACKAGE_CHANGED (an app, or one of its screens, switched on or off) is frequent: Google Play
     * services alone sends it many times a day. It starts a pass only when a whole app was switched
     * on or off (a Samsung app's replacement, or an app that gets breaks), or when a visible Samsung
     * app gained an icon. Odysseus's own passes never switch components on or off, so they cannot
     * start one.
     */
    private fun changeNeedsPass(pkg: String, intent: Intent): Boolean {
        if (pkg == packageName || !OdysseusState(this).locked) return false
        if (intent.getStringArrayExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST)?.contains(pkg) == true) return true
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm.isApplicationHidden(OdysseusAdminReceiver.component(this), pkg)) return false
        return PolicyStore.get(this).samsungApps.isSamsung(pkg) && hasIcon(pkg)
    }

    private fun hasIcon(pkg: String): Boolean =
        packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            PackageManager.ResolveInfoFlags.of(0),
        ).isNotEmpty()
}

package com.rajadi.lockdown.enforce

import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdatePolicy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import com.rajadi.lockdown.admin.KeeperAdminReceiver
import com.rajadi.lockdown.firewall.FirewallConfig
import com.rajadi.lockdown.firewall.FirewallVpnService
import com.rajadi.lockdown.policy.AppRule
import com.rajadi.lockdown.policy.Policy
import com.rajadi.lockdown.state.KeeperState
import com.rajadi.lockdown.state.PermissionLedger
import com.rajadi.lockdown.ui.HomeActivity

/**
 * An allowed app as found on this phone. [pkg] is null when nothing was found for the role.
 * [sharedWith] names an earlier role that resolved to the same package (on some brands the
 * dialer and contacts are one app). Such a role adds its permissions but no second home tile.
 */
data class ResolvedApp(val rule: AppRule, val pkg: String?, val support: List<String>, val sharedWith: String?)

/**
 * Applies the policy through Android's device owner APIs. The rule is default deny:
 * anything not named in the policy is hidden, gets no internet, and gets no sensors.
 * Every step reports what worked, so testing on each phone shows exactly what that
 * Android version supports.
 */
class Enforcer(context: Context) {
    private val ctx = context.applicationContext
    private val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
    private val pm = ctx.packageManager
    private val admin: ComponentName = KeeperAdminReceiver.component(ctx)
    private val self = ctx.packageName
    private val runtimeCache = HashMap<String, Boolean>()

    fun isDeviceOwner(): Boolean = dpm.isDeviceOwnerApp(self)

    // ----------------------------------------------------------------- resolving

    /**
     * Picks one package per role. Order: the current default app (dialer, SMS), then the named
     * packages, then the standard lookups. Disabled apps and anything under alwaysHide are skipped.
     */
    fun resolve(policy: Policy): List<ResolvedApp> {
        val claimedBy = HashMap<String, String>()
        return policy.apps.map { rule ->
            val defaults = rule.find.asSequence().filter { it.startsWith("default:") }.mapNotNull { findPackage(it) }
            val named = rule.packages.asSequence().filter { isUsable(it) }
            val lookups = rule.find.asSequence().filterNot { it.startsWith("default:") }.mapNotNull { findPackage(it) }
            val pkg = (defaults + named + lookups).firstOrNull { it != self && it !in policy.alwaysHide }
            val sharedWith = pkg?.let { claimedBy[it] }
            if (pkg != null && sharedWith == null) claimedBy[pkg] = rule.label
            ResolvedApp(rule, pkg, rule.support.filter { isInstalled(it) }, sharedWith)
        }
    }

    /** Looks an app up the standard Android way. Category and action lookups only accept preinstalled apps. */
    private fun findPackage(spec: String): String? {
        val kind = spec.substringBefore(':', "")
        val value = spec.substringAfter(':', "")
        if (kind.isEmpty() || value.isEmpty()) return null
        return when (kind) {
            "default" -> when (value) {
                "dialer" -> ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
                "sms" -> Telephony.Sms.getDefaultSmsPackage(ctx)
                else -> null
            }?.takeIf { isUsable(it) }
            "category" -> preinstalledActivityPackage(Intent(Intent.ACTION_MAIN).addCategory(value))
            "action" -> preinstalledActivityPackage(Intent(value))
            else -> null
        }
    }

    private fun preinstalledActivityPackage(intent: Intent): String? =
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()))
            .map { it.activityInfo.packageName }
            .firstOrNull { it != self && isUsable(it) }

    // ------------------------------------------------------------------- apply

    fun applyAll(policy: Policy, state: KeeperState): Report {
        val report = Report()
        if (!isDeviceOwner()) {
            report.fail("Setup", "Device owner", "Keeper is not the device owner yet. Run the setup command from the README.")
            return report
        }
        val apps = resolve(policy)
        apps.forEach { app ->
            when {
                app.pkg == null -> report.warn("Apps", app.rule.label, "Not found: " + app.rule.packages.joinToString())
                else -> report.ok(
                    "Apps", app.rule.label,
                    app.pkg +
                        (if (app.rule.internet) " (internet)" else "") +
                        (app.sharedWith?.let { " (same app as $it)" } ?: ""),
                )
            }
        }
        step(report, "Radios") { applyRadios(policy, state, report) }
        step(report, "Restrictions") { applyRestrictions(policy, state, report) }
        // Location goes after restrictions so a restriction that was just lifted cannot keep it off.
        step(report, "Radios") { applyLocation(policy, report) }
        step(report, "Packages") { sweepPackages(policy, apps, report) }
        step(report, "Permissions") { applyPermissions(policy, state, apps, report) }
        step(report, "Keyboards and accessibility") { applyInputAndAccessibility(report) }
        step(report, "Home screen") { applyHome(report) }
        step(report, "Kiosk mode") { applyLockTask(policy, state, apps, report) }
        step(report, "Firewall") { applyFirewall(apps, state, report) }
        step(report, "Lock screen") { applyKeyguard(report) }
        step(report, "System updates") { applySystemUpdates(report) }
        return report
    }

    /** Undo everything and stop being device owner. Only offered while debugMode is on. */
    fun removeLockdown(policy: Policy): Report {
        val report = Report()
        if (!isDeviceOwner()) {
            report.warn("Remove", "Device owner", "Keeper is not the device owner, nothing to remove.")
            return report
        }
        step(report, "Kiosk mode") {
            dpm.setLockTaskPackages(admin, emptyArray())
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            report.ok("Kiosk mode", "Off")
        }
        step(report, "Firewall") {
            dpm.setAlwaysOnVpnPackage(admin, null, false)
            FirewallConfig.save(ctx, emptySet())
            ctx.stopService(Intent(ctx, FirewallVpnService::class.java))
            report.ok("Firewall", "Off")
        }
        step(report, "Restrictions") {
            val keys = LinkedHashSet<String>().apply {
                addAll(managedRestrictions(policy))
                addAll(dpm.getUserRestrictions(admin).keySet())
            }
            keys.forEach { key -> runCatching { dpm.clearUserRestriction(admin, key) } }
            report.ok("Restrictions", "Cleared", "${keys.size}")
        }
        step(report, "Packages") {
            var restored = 0
            for (pkg in installedPackages()) {
                if (runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)) {
                    if (runCatching { dpm.setApplicationHidden(admin, pkg, false) }.getOrDefault(false)) restored++
                }
                if (runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)) {
                    runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), false) }
                }
            }
            report.ok("Packages", "Apps shown again", "$restored")
        }
        step(report, "Permissions") {
            dpm.setPermissionPolicy(admin, DevicePolicyManager.PERMISSION_POLICY_PROMPT)
            // Give back what Keeper took. Setting a permission back to "default" alone would only
            // unlock it, leaving it denied.
            var given = 0
            for ((pkg, perm) in PermissionLedger.all(ctx)) {
                if (setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)) given++
            }
            for (pkg in installedPackages()) {
                for (perm in requestedRuntimePermissions(pkg)) {
                    runCatching {
                        if (dpm.getPermissionGrantState(admin, pkg, perm) != DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT) {
                            dpm.setPermissionGrantState(admin, pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
                        }
                    }
                }
            }
            PermissionLedger.clear(ctx)
            report.ok("Permissions", "Back to normal prompts", "$given permissions given back")
        }
        step(report, "Keyboards and accessibility") {
            dpm.setPermittedInputMethods(admin, null)
            dpm.setPermittedAccessibilityServices(admin, null)
            report.ok("Keyboards and accessibility", "Any allowed")
        }
        step(report, "Home screen") {
            dpm.clearPackagePersistentPreferredActivities(admin, self)
            report.ok("Home screen", "Released")
        }
        step(report, "Lock screen") {
            dpm.setKeyguardDisabledFeatures(admin, DevicePolicyManager.KEYGUARD_DISABLE_FEATURES_NONE)
            report.ok("Lock screen", "Normal")
        }
        step(report, "System updates") {
            dpm.setSystemUpdatePolicy(admin, null)
            report.ok("System updates", "Normal")
        }
        step(report, "Device owner") {
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(self)
            report.ok("Device owner", "Removed", "Keeper can now be uninstalled like any app.")
        }
        return report
    }

    // ---------------------------------------------------------------- radios

    /** Wi-Fi testing only counts in debug mode, so it can never stay stuck on in a release policy. */
    private fun wifiTesting(policy: Policy, state: KeeperState) = policy.debugMode && state.allowWifi

    private fun applyRadios(policy: Policy, state: KeeperState, report: Report) {
        val wifi = ctx.getSystemService(WifiManager::class.java)
        val testing = wifiTesting(policy, state)
        val wifiAllowed = policy.radios.wifi || testing
        // Turning Wi-Fi off happens before the Wi-Fi restrictions go on. Turning it back on
        // for testing needs those restrictions lifted first.
        if (wifiAllowed) WIFI_KEYS.forEach { key -> runCatching { dpm.clearUserRestriction(admin, key) } }
        @Suppress("DEPRECATION")
        val switched = when {
            !wifiAllowed -> wifi.setWifiEnabled(false)
            testing -> wifi.setWifiEnabled(true)
            else -> true
        }
        report.ok(
            "Radios", "Wi-Fi",
            when {
                !wifiAllowed -> if (switched) "Off" else "Off by restriction"
                testing -> "On for testing. Each app is still firewalled."
                else -> "Allowed by policy"
            },
        )

        report.ok("Radios", "Bluetooth", if (policy.radios.bluetooth) "Allowed by policy" else "Off")

        val hasNfc = pm.hasSystemFeature(PackageManager.FEATURE_NFC)
        when {
            !hasNfc -> report.ok("Radios", "NFC", "This phone has no NFC hardware")
            policy.radios.nfc -> report.ok("Radios", "NFC", "Allowed by policy")
            Build.VERSION.SDK_INT >= 35 -> report.ok("Radios", "NFC", "Off")
            else -> report.warn("Radios", "NFC", "Android below 15 cannot force NFC off. Payment apps are hidden instead.")
        }

        dpm.setAutoTimeEnabled(admin, true)
        dpm.setAutoTimeZoneEnabled(admin, true)
        report.ok("Radios", "Time", "Set automatically by the network")
    }

    private fun applyLocation(policy: Policy, report: Report) {
        dpm.setLocationEnabled(admin, policy.radios.location)
        val actual = ctx.getSystemService(LocationManager::class.java).isLocationEnabled
        when {
            actual == policy.radios.location ->
                report.ok("Radios", "Location", if (actual) "On. Only Maps may use it." else "Off")
            else -> report.fail(
                "Radios", "Location",
                "Policy asks for " + (if (policy.radios.location) "on" else "off") +
                    " but it is " + (if (actual) "on" else "off") + ". A restriction or the phone is forcing it.",
            )
        }
    }

    // ---------------------------------------------------------- restrictions

    private fun wantedRestrictions(policy: Policy, state: KeeperState): Set<String> {
        val wanted = LinkedHashSet<String>()
        wanted += policy.restrictions
        if (!policy.debugMode) wanted += policy.restrictionsOutsideDebug
        // Maintenance switch in Admin: lets a PC update Keeper once debug mode is off.
        if (state.allowDebugging) wanted -= "no_debugging_features"
        wanted += TETHERING_KEYS
        wanted += LOCATION_KEYS
        if (!policy.radios.wifi && !wifiTesting(policy, state)) wanted += WIFI_KEYS
        if (!policy.radios.bluetooth) wanted += BLUETOOTH_KEYS
        if (!policy.radios.nfc) wanted += NFC_KEYS
        if (!state.allowInstalls) wanted += INSTALL_KEYS
        return wanted
    }

    private fun managedRestrictions(policy: Policy): Set<String> =
        LinkedHashSet<String>().apply {
            addAll(policy.restrictions)
            addAll(policy.restrictionsOutsideDebug)
            addAll(TETHERING_KEYS)
            addAll(LOCATION_KEYS)
            addAll(WIFI_KEYS)
            addAll(BLUETOOTH_KEYS)
            addAll(NFC_KEYS)
            addAll(INSTALL_KEYS)
        }

    private fun applyRestrictions(policy: Policy, state: KeeperState, report: Report) {
        val wanted = wantedRestrictions(policy, state)
        // Lift anything Keeper set before that the policy no longer wants, including names that
        // were removed from policy.json since the last pass.
        val previously = dpm.getUserRestrictions(admin).keySet().toSet()
        for (key in (previously + managedRestrictions(policy)) - wanted) {
            runCatching { dpm.clearUserRestriction(admin, key) }
        }
        var active = 0
        val unsupported = mutableListOf<String>()
        for (key in wanted) {
            try {
                dpm.addUserRestriction(admin, key)
                if (dpm.getUserRestrictions(admin).getBoolean(key, false)) active++ else unsupported += key
            } catch (e: Exception) {
                unsupported += key
            }
        }
        report.ok("Restrictions", "Active", "$active of ${wanted.size}")
        unsupported.forEach { report.warn("Restrictions", it, "Not supported on Android ${Build.VERSION.RELEASE}") }
        if (policy.debugMode) report.warn("Restrictions", "Debug mode", "USB debugging and factory reset stay available while testing.")
        if (state.allowInstalls) report.warn("Restrictions", "Installs", "Allowed from Admin. Turn this off when done.")
        if (state.allowDebugging && !policy.debugMode) {
            // Lifting the restriction does not switch USB debugging back on by itself.
            runCatching { dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1") }
            val on = Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            report.warn(
                "Restrictions", "USB debugging",
                if (on) "On from Admin. Turn this off when done."
                else "Allowed from Admin, but still off. Android Settings is open while this switch is on: turn on USB debugging in Developer options.",
            )
        }
    }

    // -------------------------------------------------------------- packages

    private fun keepSet(policy: Policy, apps: List<ResolvedApp>): Set<String> = buildSet {
        add(self)
        add("android")
        add("com.android.systemui")
        addAll(policy.keepEnabled)
        apps.forEach { app ->
            app.pkg?.let { add(it) }
            addAll(app.support)
        }
        currentInputMethodPackage()?.let { add(it) }
        // The phone's own launcher stays installed (it draws recents on most phones) on any brand.
        // Keeper is still the home screen. Launchers that did not come with the phone get hidden.
        addAll(preinstalledHomePackages())
    }

    private fun preinstalledHomePackages(): Set<String> =
        pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()),
        ).map { it.activityInfo.packageName }.toSet()

    private fun sweepPackages(policy: Policy, apps: List<ResolvedApp>, report: Report) {
        val keep = keepSet(policy, apps)
        val withIcon = activityPackages(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        val homeScreens = activityPackages(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        var hidden = 0
        var shown = 0
        val failed = mutableListOf<String>()
        for (pkg in installedPackages()) {
            val isHidden = runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)
            if (pkg in keep) {
                if (isHidden) runCatching { dpm.setApplicationHidden(admin, pkg, false) }
                if (runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)) {
                    runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), false) }
                }
                shown++
                continue
            }
            if (isHidden) {
                hidden++
                continue
            }
            // Background services with no screen of their own stay enabled. They still get
            // no internet (firewall) and no sensors (permissions step).
            val userFacing = pkg in withIcon || pkg in homeScreens || pkg in policy.alwaysHide
            if (!userFacing) continue
            if (hideOrSuspend(pkg)) hidden++ else failed += pkg
        }
        report.ok("Packages", "Hidden", "$hidden apps")
        report.ok("Packages", "Kept", "$shown packages (allowed apps and system parts)")
        failed.forEach { report.fail("Packages", it, "Could not hide or suspend") }
    }

    private fun hideOrSuspend(pkg: String): Boolean {
        if (runCatching { dpm.setApplicationHidden(admin, pkg, true) }.getOrDefault(false)) return true
        return runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), true).isEmpty() }.getOrDefault(false)
    }

    // ----------------------------------------------------------- permissions

    private fun applyPermissions(policy: Policy, state: KeeperState, apps: List<ResolvedApp>, report: Report) {
        val mode = if (state.setupPrompts) {
            DevicePolicyManager.PERMISSION_POLICY_PROMPT
        } else {
            DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
        }
        dpm.setPermissionPolicy(admin, mode)
        report.ok(
            "Permissions", "New permission requests",
            if (state.setupPrompts) "Prompts allowed for setup" else "Denied automatically",
        )
        if (!dpm.canAdminGrantSensorsPermissions()) {
            report.warn("Permissions", "Camera, microphone, location", "Android will not let Keeper grant these. Turn on setup prompts in Admin and allow them once by hand.")
        }

        // One set of permissions per package. When two roles share an app, it gets both sets.
        val wanted = LinkedHashMap<String, MutableSet<String>>()
        val labels = LinkedHashMap<String, MutableList<String>>()
        val allowed = HashSet<String>()
        for (app in apps) {
            val pkg = app.pkg ?: continue
            wanted.getOrPut(pkg) { mutableSetOf() } += app.rule.permissions
            labels.getOrPut(pkg) { mutableListOf() } += app.rule.label
            allowed += pkg
            allowed += app.support
        }

        val taken = mutableListOf<Pair<String, String>>()
        for ((pkg, perms) in wanted) {
            val label = labels[pkg]?.joinToString(" + ") ?: pkg
            var granted = 0
            var denied = 0
            val byHand = mutableListOf<String>()
            for (perm in requestedRuntimePermissions(pkg)) {
                if (perm in perms) {
                    if (setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)) {
                        granted++
                    } else {
                        setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
                        byHand += perm.substringAfterLast('.')
                    }
                } else if (deny(pkg, perm, taken)) {
                    denied++
                }
            }
            report.ok("Permissions", label, "$granted granted, $denied denied")
            if (byHand.isNotEmpty()) {
                report.warn("Permissions", label, "Allow by hand once: " + byHand.joinToString())
            }
        }

        // Everything else on the phone: no camera, microphone, location or other sensors.
        // Hidden apps cannot run at all, so they are skipped to keep the pass quick.
        var blocked = 0
        for (pkg in installedPackages()) {
            if (pkg == self || pkg in allowed || pkg in policy.sensorExceptions) continue
            if (runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)) continue
            for (perm in requestedRuntimePermissions(pkg)) {
                if (perm !in policy.sensorPermissions) continue
                if (deny(pkg, perm, taken)) blocked++
            }
        }
        PermissionLedger.recordAll(ctx, taken)
        report.ok("Permissions", "Everything else", "$blocked sensor permissions taken away")
    }

    /**
     * Denies and locks a permission. If the app actually had it, the pair is remembered so
     * Remove lockdown can give it back. Returns true when the state changed to denied.
     */
    private fun deny(pkg: String, perm: String, taken: MutableList<Pair<String, String>>): Boolean {
        val current = runCatching { dpm.getPermissionGrantState(admin, pkg, perm) }.getOrNull() ?: return false
        if (current == DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED) return false
        val had = pm.checkPermission(perm, pkg) == PackageManager.PERMISSION_GRANTED
        val ok = setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
        if (ok && had) taken += pkg to perm
        return ok
    }

    private fun setGrant(pkg: String, perm: String, grant: Int): Boolean =
        runCatching { dpm.setPermissionGrantState(admin, pkg, perm, grant) }.getOrDefault(false)

    // --------------------------------------------- keyboards and accessibility

    private fun applyInputAndAccessibility(report: Report) {
        // An empty list means only the keyboards and accessibility services built into the phone.
        val keyboards = dpm.setPermittedInputMethods(admin, emptyList())
        val accessibility = dpm.setPermittedAccessibilityServices(admin, emptyList())
        if (keyboards) report.ok("Keyboards and accessibility", "Keyboards", "Built-in only") else report.warn("Keyboards and accessibility", "Keyboards", "Could not restrict")
        if (accessibility) report.ok("Keyboards and accessibility", "Accessibility services", "Built-in only") else report.warn("Keyboards and accessibility", "Accessibility services", "Could not restrict")
    }

    // ------------------------------------------------------------ home, kiosk

    private fun applyHome(report: Report) {
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        dpm.addPersistentPreferredActivity(admin, filter, ComponentName(ctx, HomeActivity::class.java))
        report.ok("Home screen", "Keeper is the home screen")
    }

    private fun applyLockTask(policy: Policy, state: KeeperState, apps: List<ResolvedApp>, report: Report) {
        if (!policy.lockTask) {
            dpm.setLockTaskPackages(admin, emptyArray())
            report.warn("Kiosk mode", "Off by policy")
            return
        }
        val maintenance = state.allowDebugging && !policy.debugMode
        val packages = LinkedHashSet<String>().apply {
            add(self)
            apps.forEach { app ->
                app.pkg?.let { add(it) }
                addAll(app.support)
            }
            addAll(policy.lockTaskExtras.filter { isInstalled(it) })
            // While the USB debugging switch is on, Settings opens so Developer options can be reached.
            if (maintenance) add("com.android.settings")
        }
        dpm.setLockTaskPackages(admin, packages.toTypedArray())
        // Status bar info, notifications (quick settings stay off), home and recents buttons, the
        // power menu and the lock screen. Screens from any other app are blocked even when an
        // allowed app tries to open them inside its own window (for example a Settings page).
        dpm.setLockTaskFeatures(
            admin,
            DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or
                DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS or
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW or
                DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK,
        )
        report.ok("Kiosk mode", "On", "${packages.size} packages may open")
        if (maintenance) report.warn("Kiosk mode", "Android Settings", "Open while USB debugging is allowed from Admin.")
    }

    // --------------------------------------------------------------- firewall

    private fun applyFirewall(apps: List<ResolvedApp>, state: KeeperState, report: Report) {
        val internet = apps.filter { it.rule.internet }.mapNotNull { it.pkg }.toMutableSet()
        if (state.mapsOnline) {
            apps.firstOrNull { it.rule.role == "maps" }?.pkg?.let { internet += it }
        }
        FirewallConfig.save(ctx, internet)
        dpm.setAlwaysOnVpnPackage(admin, self, true, internet)
        FirewallVpnService.reload(ctx)
        report.ok(
            "Firewall", "Always on, lockdown",
            if (internet.isEmpty()) "No app has internet" else "Internet only for: " + internet.joinToString(),
        )
        if (state.mapsOnline) report.warn("Firewall", "Maps online", "Maps can download offline areas. Turn this off in Admin when done.")
    }

    // ------------------------------------------------------ lock screen, updates

    private fun applyKeyguard(report: Report) {
        var flags = DevicePolicyManager.KEYGUARD_DISABLE_WIDGETS_ALL
        if (Build.VERSION.SDK_INT >= 34) flags = flags or DevicePolicyManager.KEYGUARD_DISABLE_SHORTCUTS_ALL
        dpm.setKeyguardDisabledFeatures(admin, flags)
        report.ok("Lock screen", if (Build.VERSION.SDK_INT >= 34) "Widgets and shortcuts off" else "Widgets off")
    }

    private fun applySystemUpdates(report: Report) {
        dpm.setSystemUpdatePolicy(admin, SystemUpdatePolicy.createPostponeInstallPolicy())
        report.ok("System updates", "Postponed", "Install updates on purpose from Admin later.")
    }

    // ---------------------------------------------------------------- helpers

    fun isInstalled(pkg: String): Boolean = applicationInfo(pkg)?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 } ?: false

    /** Installed and not disabled. */
    private fun isUsable(pkg: String): Boolean = applicationInfo(pkg)?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 && it.enabled } ?: false

    private fun applicationInfo(pkg: String): ApplicationInfo? = try {
        pm.getApplicationInfo(
            pkg,
            PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        )
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun installedPackages(): List<String> =
        pm.getInstalledApplications(
            PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        )
            .filter { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
            .map { it.packageName }

    private fun activityPackages(intent: Intent): Set<String> =
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            .map { it.activityInfo.packageName }
            .toSet()

    private fun requestedRuntimePermissions(pkg: String): List<String> = try {
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.MATCH_UNINSTALLED_PACKAGES
        val info = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        info.requestedPermissions?.filter { isRuntimePermission(it) } ?: emptyList()
    } catch (e: PackageManager.NameNotFoundException) {
        emptyList()
    }

    private fun isRuntimePermission(perm: String): Boolean = runtimeCache.getOrPut(perm) {
        try {
            pm.getPermissionInfo(perm, 0).protection == PermissionInfo.PROTECTION_DANGEROUS
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun currentInputMethodPackage(): String? =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
            ?.takeIf { it.isNotBlank() }

    private inline fun step(report: Report, area: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            report.fail(area, "Step failed", e.javaClass.simpleName + ": " + (e.message ?: "no details"))
        }
    }

    private companion object {
        val WIFI_KEYS = listOf("no_config_wifi", "no_change_wifi_state", "no_add_wifi_config", "no_wifi_direct")
        val TETHERING_KEYS = listOf("no_config_tethering", "no_wifi_tethering")
        val BLUETOOTH_KEYS = listOf("no_bluetooth", "no_config_bluetooth", "no_bluetooth_sharing")
        // no_near_field_communication_radio (Android 15+) turns NFC off and keeps it off.
        val NFC_KEYS = listOf("no_near_field_communication_radio", "no_outgoing_beam")
        val INSTALL_KEYS = listOf("no_install_apps", "no_install_unknown_sources", "no_install_unknown_sources_globally")
        val LOCATION_KEYS = listOf("no_config_location")
    }
}

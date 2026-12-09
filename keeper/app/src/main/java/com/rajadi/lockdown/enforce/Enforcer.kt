package com.rajadi.lockdown.enforce

import android.Manifest
import android.app.PendingIntent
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
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import com.rajadi.lockdown.admin.KeeperAdminReceiver
import com.rajadi.lockdown.breaks.Breaks
import com.rajadi.lockdown.firewall.FirewallConfig
import com.rajadi.lockdown.firewall.FirewallVpnService
import com.rajadi.lockdown.policy.AppRule
import com.rajadi.lockdown.policy.BluetoothMode
import com.rajadi.lockdown.policy.Policy
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.policy.WifiMode
import com.rajadi.lockdown.radios.BluetoothGuard
import com.rajadi.lockdown.receivers.UninstallResultReceiver
import com.rajadi.lockdown.state.KeeperState
import com.rajadi.lockdown.state.PermissionLedger
import com.rajadi.lockdown.state.Window
import com.rajadi.lockdown.ui.HomeActivity
import java.text.DateFormat
import java.util.Date

/**
 * An allowed app as found on this phone. [pkg] is null when nothing was found for the role.
 * [sharedWith] names an earlier role that resolved to the same package (on some brands the
 * dialer and contacts are one app). Such a role adds its permissions but no second home tile.
 */
data class ResolvedApp(val rule: AppRule, val pkg: String?, val support: List<String>, val sharedWith: String?) {
    /** True when the package picked for this role may reach the internet. */
    val online: Boolean get() = pkg != null && rule.isOnline(pkg)
}

/** What the last pass kept visible (allowed apps and system parts), for the package watcher. */
object LastPass {
    @Volatile
    var kept: Set<String> = emptySet()
}

/**
 * Applies the policy through Android's device owner APIs. Apps that came with the phone are
 * default deny: anything not named in the policy is hidden, gets no internet, and gets no sensors.
 * Apps installed from Play Store (when it is open) are allowed unless the blocklist names them:
 * they stay, reach the internet with breaks, and ask for permissions the normal way.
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
        // A policy.json that could not be read: the pass goes on with the last good policy (or the
        // built-in fallback), and says so as a failure.
        PolicyStore.problem?.let { report.fail("Policy", "policy.json", it) }
        val apps = resolve(policy)
        val yours = userApps(policy, apps)
        apps.forEach { app ->
            when {
                app.pkg == null -> report.warn("Apps", app.rule.label, "Not found: " + app.rule.packages.joinToString())
                else -> report.ok(
                    "Apps", app.rule.label,
                    app.pkg +
                        (if (app.online) " (internet)" else "") +
                        (app.sharedWith?.let { " (same app as $it)" } ?: ""),
                )
            }
        }
        if (policy.userApps.playStore || yours.isNotEmpty()) {
            report.ok("Apps", "Your apps", if (yours.isEmpty()) "None yet. Play Store is open." else yours.sorted().joinToString())
        }
        step(report, "Animations") { applyAnimations(policy, report) }
        step(report, "USB debugging") { applyAdbAuthorization(report) }
        // Each radio is its own step, so one failing cannot leave the next one unapplied.
        step(report, "Radios") { applyWifi(policy, state, report) }
        step(report, "Radios") { applyBluetooth(policy, state, report) }
        step(report, "Radios") { applyNfcAndTime(policy, report) }
        step(report, "Restrictions") { applyRestrictions(policy, state, report) }
        // Location goes after restrictions so a restriction that was just lifted cannot keep it off.
        step(report, "Radios") { applyLocation(policy, report) }
        // Kiosk mode and firewall right after the restrictions: when a maintenance window closes,
        // Android Settings and any extra internet access end within a second, not after the slow steps.
        step(report, "Kiosk mode") { applyLockTask(policy, state, apps, report) }
        step(report, "Firewall") { applyFirewall(policy, apps, yours, state, report) }
        step(report, "Background apps") { applyBackgroundApps(apps, report) }
        step(report, "USB") { reportUsb(policy, state, report) }
        step(report, "Packages") { sweepPackages(policy, apps, yours, report) }
        step(report, "Browser") { applyBrowser(policy, report) }
        step(report, "Permissions") { applyPermissions(policy, state, apps, yours, report) }
        step(report, "Breaks") { applyBreaks(policy, yours, report) }
        step(report, "Keyboards and accessibility") { applyInputAndAccessibility(report) }
        step(report, "Home screen") { applyHome(report) }
        step(report, "Lock screen") { applyKeyguard(report) }
        step(report, "System updates") { applySystemUpdates(report) }
        // Last, once pairing is locked again and Settings is closed: what is paired now is the safe list.
        step(report, "Radios") { takeSafeList(policy, state, report) }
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
        step(report, "Browser") {
            policy.blocked.onlyBrowser?.takeIf { isInstalled(it) }?.let { dpm.setApplicationRestrictions(admin, it, Bundle()) }
            report.ok("Browser", "Blocked sites cleared")
        }
        step(report, "Firewall") {
            dpm.setAlwaysOnVpnPackage(admin, null, false)
            Breaks.clear(ctx)
            FirewallConfig.save(ctx, emptySet())
            ctx.stopService(Intent(ctx, FirewallVpnService::class.java))
            report.ok("Firewall", "Off")
        }
        step(report, "Background apps") {
            dpm.setUserControlDisabledPackages(admin, emptyList())
            for (pkg in addedPackages()) {
                if (runCatching { dpm.isUninstallBlocked(admin, pkg) }.getOrDefault(false)) {
                    runCatching { dpm.setUninstallBlocked(admin, pkg, false) }
                }
            }
            report.ok("Background apps", "Normal")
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
            // unlock it, leaving it denied. Ones that cannot be given back stay on the list (and
            // in the report); an app that is no longer installed has nothing to give back to.
            var given = 0
            val notGiven = mutableListOf<Pair<String, String>>()
            for ((pkg, perm) in PermissionLedger.all(ctx)) {
                when {
                    !isInstalled(pkg) -> Unit
                    setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) -> given++
                    else -> notGiven += pkg to perm
                }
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
            PermissionLedger.keepOnly(ctx, notGiven)
            report.ok("Permissions", "Back to normal prompts", "$given permissions given back")
            if (notGiven.isNotEmpty()) {
                report.fail(
                    "Permissions", "Not given back",
                    "${notGiven.size}, kept on the list: " +
                        notGiven.take(10).joinToString { "${it.first} ${it.second.substringAfterLast('.')}" } +
                        if (notGiven.size > 10) ", ..." else "",
                )
            }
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
        step(report, "Animations") {
            if (canWriteSystemSettings()) {
                ANIMATION_KEYS.forEach { runCatching { Settings.Global.putFloat(ctx.contentResolver, it, 1f) } }
                report.ok("Animations", "Back to normal")
            }
        }
        step(report, "USB debugging") {
            if (canWriteSystemSettings()) {
                Settings.Global.putLong(ctx.contentResolver, ADB_ALLOWED_CONNECTION_TIME, ADB_DEFAULT_CONNECTION_TIME)
                report.ok("USB debugging", "Allowed PCs", "Back to Android's default: forgotten after 7 days without a connection.")
            }
        }
        step(report, "Device owner") {
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(self)
            report.ok("Device owner", "Removed", "Keeper can now be uninstalled like any app.")
        }
        return report
    }

    // ------------------------------------------------------------- animations

    /** Granted once from the PC (adb shell pm grant ...); a device owner cannot grant it to itself. */
    private fun canWriteSystemSettings(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Android's three animation speeds at zero: screens, transitions and in-app motion are instant everywhere. */
    private fun applyAnimations(policy: Policy, report: Report) {
        if (policy.animations) return report.ok("Animations", "Left as the phone has them")
        if (canWriteSystemSettings()) {
            ANIMATION_KEYS.forEach { runCatching { Settings.Global.putFloat(ctx.contentResolver, it, 0f) } }
        }
        val off = ANIMATION_KEYS.all { Settings.Global.getFloat(ctx.contentResolver, it, 1f) == 0f }
        if (off) {
            report.ok("Animations", "Off everywhere", "Screens open and close at once, in every app.")
        } else {
            report.warn(
                "Animations", "Still on",
                "Keeper needs one permission, given from the PC: adb shell pm grant $self android.permission.WRITE_SECURE_SETTINGS",
            )
        }
    }

    // ---------------------------------------------------------- USB debugging

    /**
     * Android forgets a PC allowed with "Always allow from this computer" once it has not connected
     * for 7 days, and its "Allow USB debugging?" prompt can only appear while kiosk mode lets the
     * system UI open (debug mode, or Admin's USB debugging window). At 0 an allowed PC stays allowed,
     * so the adb escape hatch and updating Keeper keep working on a phone that rarely meets its PC.
     */
    private fun applyAdbAuthorization(report: Report) {
        if (!canWriteSystemSettings()) {
            return report.warn(
                "USB debugging", "Allowed PCs",
                "Android forgets an allowed PC after 7 days without a connection. To keep it allowed, Keeper needs one permission from the PC: adb shell pm grant $self android.permission.WRITE_SECURE_SETTINGS",
            )
        }
        runCatching { Settings.Global.putLong(ctx.contentResolver, ADB_ALLOWED_CONNECTION_TIME, 0L) }
        if (Settings.Global.getLong(ctx.contentResolver, ADB_ALLOWED_CONNECTION_TIME, -1L) == 0L) {
            report.ok("USB debugging", "Allowed PCs", "A PC allowed with \"Always allow from this computer\" stays allowed.")
        } else {
            report.warn("USB debugging", "Allowed PCs", "Android did not keep the setting: an allowed PC is forgotten after 7 days without a connection.")
        }
    }

    // ---------------------------------------------------------------- radios

    /** Wi-Fi testing only counts in debug mode with Wi-Fi off by policy, so it can never stay stuck on. */
    private fun wifiTesting(policy: Policy, state: KeeperState) =
        policy.debugMode && state.allowWifi && policy.radios.wifi == WifiMode.OFF

    // Admin's maintenance windows, each only where the policy makes it mean something.
    private fun joiningWifi(policy: Policy, state: KeeperState) =
        policy.radios.wifi == WifiMode.SAVED && state.isOpen(Window.JOIN_WIFI)

    private fun pairingBluetooth(policy: Policy, state: KeeperState) =
        policy.radios.bluetooth == BluetoothMode.SAFE_LIST && state.isOpen(Window.PAIR_BLUETOOTH)

    private fun usbTransferOpen(policy: Policy, state: KeeperState) =
        (!policy.usb.fileTransfer || !policy.usb.drives) && state.isOpen(Window.USB_TRANSFER)

    private fun debuggingOpen(policy: Policy, state: KeeperState) = state.allowDebugging && !policy.debugMode

    /**
     * Bluetooth must be held off in safe-list mode: something not on the list connected or is
     * paired, or Keeper cannot watch what connects. Worked out from the saved state, so the
     * restrictions step gets it right even if the Bluetooth step failed.
     */
    private fun safeListOff(policy: Policy, state: KeeperState): Boolean =
        policy.radios.bluetooth == BluetoothMode.SAFE_LIST && BluetoothGuard.hasRadio(ctx) &&
            ((state.bluetoothBlocked.isNotEmpty() && !pairingBluetooth(policy, state)) || !BluetoothGuard.canUse(ctx))

    private fun applyNfcAndTime(policy: Policy, report: Report) {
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

    private fun applyWifi(policy: Policy, state: KeeperState, report: Report) {
        val wifi = ctx.getSystemService(WifiManager::class.java)
        val mode = policy.radios.wifi
        val testing = wifiTesting(policy, state)
        val on = mode != WifiMode.OFF || testing
        @Suppress("DEPRECATION")
        val switched = when {
            // Off goes before the Wi-Fi restrictions lock it off.
            !on -> wifi.setWifiEnabled(false)
            mode == WifiMode.ALLOWED -> true
            wifi.isWifiEnabled -> true // already on: the locks stay as they are
            else -> {
                // Switching on needs only the on/off lock lifted, for a moment; the restrictions step puts it back.
                runCatching { dpm.clearUserRestriction(admin, "no_change_wifi_state") }
                wifi.setWifiEnabled(true)
            }
        }
        report.ok(
            "Radios", "Wi-Fi",
            when {
                !on -> if (switched) "Off" else "Off by restriction"
                testing -> "On for testing. Each app is still firewalled."
                mode == WifiMode.ALLOWED -> "Allowed by policy"
                joiningWifi(policy, state) ->
                    "Saved networks only; joining a new one until ${time(state.openUntil(Window.JOIN_WIFI))}. Apps stay firewalled."
                else -> "Saved networks only. Joining a new one needs Admin. Apps stay firewalled."
            },
        )
        if (on && !switched) report.warn("Radios", "Wi-Fi", "Could not switch Wi-Fi on")
    }

    private fun applyBluetooth(policy: Policy, state: KeeperState, report: Report) {
        when (policy.radios.bluetooth) {
            BluetoothMode.OFF -> return report.ok("Radios", "Bluetooth", "Off")
            BluetoothMode.ALLOWED -> return report.ok("Radios", "Bluetooth", "Allowed by policy")
            BluetoothMode.SAFE_LIST -> Unit
        }
        if (!BluetoothGuard.hasRadio(ctx)) return report.ok("Radios", "Bluetooth", "This phone has no Bluetooth")
        // Keeper needs "Nearby devices" to see what connects. As device owner it gives this to itself.
        setGrant(self, Manifest.permission.BLUETOOTH_CONNECT, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        if (!BluetoothGuard.canUse(ctx)) {
            return report.fail("Radios", "Bluetooth", "Off. Keeper could not get Bluetooth access (Nearby devices), so it cannot guard a safe list.")
        }
        val pairing = pairingBluetooth(policy, state)
        if (pairing) state.safeListPending = true
        val on = BluetoothGuard.isOn(ctx)
        val safe = state.safeDevices
        // A settled list (not right after a pairing window): anything paired that is not on it
        // switches Bluetooth off. Paired devices can only be read while Bluetooth is on; when it is
        // off, the check runs the moment it comes on (BluetoothGuard).
        if (!pairing && on && safe != null && !state.safeListPending && state.bluetoothBlocked.isEmpty()) {
            BluetoothGuard.paired(ctx)?.firstOrNull { !BluetoothGuard.isSafe(safe, it.address) }?.let {
                state.bluetoothBlocked = "${it.name} (${it.address}) is paired but not on the safe list"
            }
        }
        if (!pairing && state.bluetoothBlocked.isNotEmpty()) {
            BluetoothGuard.switchOff(ctx)
            return report.fail("Radios", "Bluetooth", "Off: ${state.bluetoothBlocked}. Turn it back on in Admin.")
        }
        val switched = on || run {
            // Switching on needs the off-lock lifted, for a moment; the restrictions step decides whether it returns.
            runCatching { dpm.clearUserRestriction(admin, "no_bluetooth") }
            BluetoothGuard.switchOn(ctx)
        }
        val names = safe.orEmpty().joinToString { it.name }.ifEmpty { "none yet" }
        report.ok(
            "Radios", "Bluetooth",
            if (pairing) "Pairing open until ${time(state.openUntil(Window.PAIR_BLUETOOTH))}. What is paired when it closes becomes the safe list."
            else "Safe devices only: $names. Pairing, sharing and Bluetooth settings are locked.",
        )
        if (!switched) report.warn("Radios", "Bluetooth", "Could not switch Bluetooth on")
    }

    /**
     * The last step of a pass: on first lock, or after a pairing window, the devices paired now
     * become the safe list. It runs after pairing is locked again and Settings is closed, so
     * nothing can be paired between taking the list and locking the door.
     */
    private fun takeSafeList(policy: Policy, state: KeeperState, report: Report) {
        if (policy.radios.bluetooth != BluetoothMode.SAFE_LIST || pairingBluetooth(policy, state)) return
        if (!BluetoothGuard.hasRadio(ctx) || !BluetoothGuard.canUse(ctx)) return
        if (state.safeDevices != null && !state.safeListPending) {
            // A restart that had to wait for a call to end.
            if (state.bluetoothRestartPending && BluetoothGuard.isOn(ctx)) restartBluetooth(state, report)
            return
        }
        if (!BluetoothGuard.isOn(ctx)) {
            // The list is read when Bluetooth comes on: switching it on starts another pass.
            return report.warn("Radios", "Bluetooth safe list", "Made once Bluetooth is on, from the devices paired then.")
        }
        val paired = BluetoothGuard.paired(ctx) ?: return
        state.safeDevices = paired
        state.safeListPending = false
        report.ok("Radios", "Bluetooth safe list", paired.joinToString { it.name }.ifEmpty { "No devices paired" })
        restartBluetooth(state, report)
    }

    /**
     * Something that connected without pairing while the pairing window was open is not on the
     * safe list (only paired devices are), and no new "connected" event would ever come to catch
     * it. A restart drops every link; the paired devices on the list reconnect by themselves within
     * seconds. During a call it waits for the call to end, so the call's audio is not cut off.
     */
    private fun restartBluetooth(state: KeeperState, report: Report) {
        val mode = ctx.getSystemService(AudioManager::class.java)?.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) {
            state.bluetoothRestartPending = true
            return report.warn("Radios", "Bluetooth restart", "Waits for the call to end, so its audio is not cut off.")
        }
        state.bluetoothRestartPending = false
        if (!BluetoothGuard.switchOff(ctx) || !waitUntil { !BluetoothGuard.isOn(ctx) }) {
            return report.warn("Radios", "Bluetooth restart", "Android did not switch Bluetooth off, so links made during pairing were not dropped.")
        }
        BluetoothGuard.switchOn(ctx)
        if (waitUntil { BluetoothGuard.isOn(ctx) }) {
            report.ok("Radios", "Bluetooth restarted", "Every link dropped; only devices on the safe list reconnect.")
        } else {
            report.warn("Radios", "Bluetooth restart", "Bluetooth did not come back on by itself. Admin can switch it on.")
        }
    }

    /** Checks [done] every 200 ms for up to 8 seconds. Runs on Keeper's worker thread, never the screen's. */
    private fun waitUntil(done: () -> Boolean): Boolean {
        repeat(40) {
            if (done()) return true
            Thread.sleep(200)
        }
        return done()
    }

    private fun reportUsb(policy: Policy, state: KeeperState, report: Report) {
        val active = dpm.getUserRestrictions(admin)
        val transferBlocked = active.getBoolean("no_usb_file_transfer", false)
        val drivesBlocked = active.getBoolean("no_physical_media", false)
        when {
            usbTransferOpen(policy, state) ->
                report.warn("USB", "File transfer", "Open until ${time(state.openUntil(Window.USB_TRANSFER))}: a PC can copy files, USB drives mount.")
            policy.usb.fileTransfer && policy.usb.drives -> report.ok("USB", "File transfer", "Allowed by policy")
            else -> {
                val wanted = (!policy.usb.fileTransfer && !transferBlocked) || (!policy.usb.drives && !drivesBlocked)
                if (wanted) {
                    report.fail("USB", "File transfer", "Should be blocked but Android did not accept the restriction.")
                } else {
                    report.ok(
                        "USB", "File transfer",
                        when {
                            !policy.usb.fileTransfer && !policy.usb.drives ->
                                "Charging and headphones only: no file transfer, no USB drives or memory cards."
                            !policy.usb.fileTransfer -> "No file transfer to a PC."
                            else -> "USB drives and memory cards do not mount."
                        } + " Admin can open it for a short time.",
                    )
                }
            }
        }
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
        when (policy.radios.wifi) {
            WifiMode.OFF -> if (!wifiTesting(policy, state)) wanted += WIFI_KEYS
            // Saved networks keep working; adding or changing one is locked except while joining from Admin.
            WifiMode.SAVED -> wanted += if (joiningWifi(policy, state)) listOf("no_wifi_direct") else WIFI_KEYS
            WifiMode.ALLOWED -> Unit
        }
        when (policy.radios.bluetooth) {
            BluetoothMode.OFF -> wanted += BLUETOOTH_KEYS
            BluetoothMode.SAFE_LIST -> {
                wanted += "no_bluetooth_sharing"
                if (!pairingBluetooth(policy, state)) wanted += "no_config_bluetooth"
                if (safeListOff(policy, state)) wanted += "no_bluetooth"
            }
            BluetoothMode.ALLOWED -> Unit
        }
        if (!policy.radios.nfc) wanted += NFC_KEYS
        // Play Store open: only installing from anywhere else is locked. Admin's installs window
        // lifts that too, for Keeper's own apps (Notifications, Notes) installed from the PC.
        if (!state.allowInstalls) wanted += if (policy.userApps.playStore) UNKNOWN_SOURCE_KEYS else INSTALL_KEYS
        if (!usbTransferOpen(policy, state)) {
            if (!policy.usb.fileTransfer) wanted += "no_usb_file_transfer"
            if (!policy.usb.drives) wanted += "no_physical_media"
        }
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
            addAll(USB_KEYS)
        }

    private fun applyRestrictions(policy: Policy, state: KeeperState, report: Report) {
        val wanted = wantedRestrictions(policy, state)
        // Lift anything Keeper set before that the policy no longer wants, including names that
        // were removed from policy.json since the last pass.
        val previously = dpm.getUserRestrictions(admin).keySet().toSet()
        for (key in (previously + managedRestrictions(policy)) - wanted) {
            runCatching { dpm.clearUserRestriction(admin, key) }
        }
        // Every wanted name is tried, then checked against what Android actually enforces. One that
        // is not active is a failure, unless it belongs to a newer Android version than this one.
        val userManager = ctx.getSystemService(UserManager::class.java)
        var active = 0
        val newer = mutableListOf<String>()
        val refused = mutableListOf<String>()
        for (key in wanted) {
            runCatching { dpm.addUserRestriction(admin, key) }
            when {
                userManager.hasUserRestriction(key) -> active++
                (RESTRICTION_MIN_SDK[key] ?: 0) > Build.VERSION.SDK_INT -> newer += key
                else -> refused += key
            }
        }
        report.ok("Restrictions", "Active", "$active of ${wanted.size}")
        newer.forEach { report.warn("Restrictions", it, "Not on this Android version (${Build.VERSION.RELEASE})") }
        refused.forEach { report.fail("Restrictions", it, "Android did not apply it") }
        if (policy.debugMode) report.warn("Restrictions", "Debug mode", "USB debugging and factory reset stay available while testing.")
        if (state.allowInstalls) report.warn("Restrictions", "Installs", "Allowed from Admin until ${time(state.openUntil(Window.INSTALLS))}.")
        if (debuggingOpen(policy, state)) {
            // Lifting the restriction does not switch USB debugging back on by itself.
            runCatching { dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1") }
            val on = Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            val until = time(state.openUntil(Window.USB_DEBUGGING))
            report.warn(
                "Restrictions", "USB debugging",
                if (on) "On from Admin until $until."
                else "Allowed from Admin until $until, but still off. Admin opens Developer options: turn on USB debugging there.",
            )
        }
    }

    // -------------------------------------------------------------- packages

    private fun keepSet(policy: Policy, apps: List<ResolvedApp>, yours: Set<String>): Set<String> = buildSet {
        addAll(builtInKeep(policy, apps))
        addAll(yours)
    }

    /** What Keeper keeps whatever the blocklist says: itself, the system, the allowed apps and their helpers. */
    private fun builtInKeep(policy: Policy, apps: List<ResolvedApp>): Set<String> = buildSet {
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

    private fun sweepPackages(policy: Policy, apps: List<ResolvedApp>, yours: Set<String>, report: Report) {
        val keep = keepSet(policy, apps, yours)
        LastPass.kept = keep
        val withIcon = activityPackages(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        val homeScreens = activityPackages(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        val browsers = webLinkPackages()
        var hidden = 0
        var shown = 0
        val failed = mutableListOf<String>()
        val removed = mutableListOf<String>()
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
            val blocked = blockReason(policy, pkg, browsers)
            // A blocked app someone installed: removed. (One that could not be removed was hidden instead.)
            if (blocked != null && !cameWithPhone(pkg)) {
                if (isHidden) hidden++ else removeBlocked(pkg)
                removed += "$pkg ($blocked)" + if (isHidden) ": could not be uninstalled, so it is hidden" else ""
                continue
            }
            // Installed while this pass was running: yours, so it stays. The pass it set off adds its internet.
            if (blocked == null && !isHidden && isYoursKind(policy, pkg)) {
                shown++
                continue
            }
            if (isHidden) {
                hidden++
                continue
            }
            // Background services with no screen of their own stay enabled. They still get
            // no internet (firewall) and no sensors (permissions step). Blocked ones are hidden anyway.
            val userFacing = pkg in withIcon || pkg in homeScreens || pkg in policy.alwaysHide || blocked != null
            if (!userFacing) continue
            if (hideOrSuspend(pkg)) hidden++ else failed += pkg
        }
        report.ok("Packages", "Hidden", "$hidden apps")
        report.ok("Packages", "Kept", "$shown packages (allowed apps, your apps and system parts)")
        removed.forEach { report.warn("Packages", "Blocked app removed", it) }
        failed.forEach { report.fail("Packages", it, "Could not hide or suspend") }
    }

    // ------------------------------------------------------- your apps, blocklist

    /**
     * Your apps: installed from Play Store (while it is open) or named under userApps.preinstalled,
     * and not blocked. They stay, reach the internet with breaks, and ask for permissions the normal way.
     */
    fun userApps(policy: Policy, apps: List<ResolvedApp>): Set<String> {
        val builtIn = builtInKeep(policy, apps)
        val browsers = webLinkPackages()
        return installedPackages().filter { pkg ->
            pkg !in builtIn && isYoursKind(policy, pkg) && blockReason(policy, pkg, browsers) == null
        }.toSet()
    }

    /** Named under userApps.preinstalled, or installed later (from Play Store) while it is open. Says nothing about the blocklist. */
    private fun isYoursKind(policy: Policy, pkg: String): Boolean = when {
        pkg in policy.userApps.preinstalled -> true
        cameWithPhone(pkg) -> false
        else -> policy.userApps.playStore
    }

    /**
     * Checks one package the moment it is installed or updated, before the full pass that follows.
     * A blocked app is paused at once and uninstalled (or hidden, if it came with the phone).
     * Returns why, or null when it may stay.
     */
    fun guard(policy: Policy, pkg: String): String? {
        if (!isDeviceOwner() || !isInstalled(pkg)) return null
        if (pkg in builtInKeep(policy, resolve(policy))) return null
        val reason = blockReason(policy, pkg, webLinkPackages(pkg)) ?: return null
        if (cameWithPhone(pkg)) hideOrSuspend(pkg) else removeBlocked(pkg)
        return reason
    }

    private fun blockReason(policy: Policy, pkg: String, browsers: Set<String>): String? =
        policy.blocked.reason(pkg, isGame(pkg), pkg in browsers)

    /**
     * A blocked app from Play Store: paused at once so it cannot open, then uninstalled. A device
     * owner uninstalls without asking. If uninstalling fails, [UninstallResultReceiver] hides it.
     */
    private fun removeBlocked(pkg: String) {
        runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), true) }
        val result = PendingIntent.getBroadcast(
            ctx, pkg.hashCode(),
            Intent(ctx, UninstallResultReceiver::class.java).putExtra(UninstallResultReceiver.EXTRA_PACKAGE, pkg),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        runCatching { pm.packageInstaller.uninstall(pkg, result.intentSender) }.onFailure { hideOrSuspend(pkg) }
    }

    /** Came with the phone (a system app, even one updated from Play Store), as opposed to installed later. */
    private fun cameWithPhone(pkg: String): Boolean =
        applicationInfo(pkg)?.let { it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 } ?: false

    @Suppress("DEPRECATION")
    private fun isGame(pkg: String): Boolean =
        applicationInfo(pkg)?.let { it.category == ApplicationInfo.CATEGORY_GAME || it.flags and ApplicationInfo.FLAG_IS_GAME != 0 } ?: false

    /**
     * Apps that open a link to any website, which only browsers do. Other apps open links to their
     * own sites only. [pkg] limits the check to one app.
     */
    private fun webLinkPackages(pkg: String? = null): Set<String> {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://keeper-check.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        pkg?.let { probe.setPackage(it) }
        // Hidden apps count too, so a browser hidden earlier is not mistaken for one of your apps.
        val flags = PackageManager.MATCH_ALL.toLong() or PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()
        return pm.queryIntentActivities(probe, PackageManager.ResolveInfoFlags.of(flags))
            .map { it.activityInfo.packageName }
            .toSet()
    }

    // --------------------------------------------------------------- browser

    /**
     * The one allowed browser (Brave) gets the blocked sites as its own managed policy, the same
     * way a company sets Chrome's. Private tabs are off (they would not keep a history) and Brave
     * News, a feed, is off. Brave shows what it received at brave://policy.
     */
    private fun applyBrowser(policy: Policy, report: Report) {
        val browser = policy.blocked.onlyBrowser ?: return
        if (!isInstalled(browser)) {
            return report.warn("Browser", browser, "Not installed yet. Install it from Play Store: it is the only browser allowed.")
        }
        val wanted = Bundle().apply {
            putStringArray("URLBlocklist", policy.blocked.sites.toTypedArray())
            putInt("IncognitoModeAvailability", 1)
            putBoolean("BraveNewsDisabled", true)
        }
        if (!sameBundle(dpm.getApplicationRestrictions(admin, browser), wanted)) {
            dpm.setApplicationRestrictions(admin, browser, wanted)
        }
        report.ok(
            "Browser", browser,
            "${policy.blocked.sites.size} sites blocked, private tabs off, Brave News off. To check: open brave://policy on the phone.",
        )
    }

    private fun sameBundle(a: Bundle, b: Bundle): Boolean =
        a.keySet() == b.keySet() && b.keySet().all { key ->
            @Suppress("DEPRECATION")
            val x = a.get(key)
            @Suppress("DEPRECATION")
            val y = b.get(key)
            if (x is Array<*> && y is Array<*>) x.contentEquals(y) else x == y
        }

    // ---------------------------------------------------------------- breaks

    /**
     * Internet breaks run in the firewall service; this step gives Keeper what it needs (notices,
     * and seeing when a call is on) and says whether they run.
     */
    private fun applyBreaks(policy: Policy, yours: Set<String>, report: Report) {
        if (!policy.userApps.playStore && yours.isEmpty()) return
        setGrant(self, Manifest.permission.POST_NOTIFICATIONS, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        setGrant(self, Manifest.permission.READ_PHONE_STATE, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        val b = policy.breaks
        val problem = Breaks.problem(ctx)
        when {
            !b.enabled -> report.ok("Breaks", "Internet breaks", "Off by policy")
            problem != null -> report.warn("Breaks", "Internet breaks", problem)
            else -> report.ok(
                "Breaks", "Internet breaks",
                "After ${b.useMinutes} min in one of your apps, ${b.breakMinutes} min without internet while it is on screen. " +
                    "Never during a call. The count starts over after ${b.resetAfterMinutes} min away.",
            )
        }
    }

    private fun hideOrSuspend(pkg: String): Boolean {
        if (runCatching { dpm.setApplicationHidden(admin, pkg, true) }.getOrDefault(false)) return true
        return runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), true).isEmpty() }.getOrDefault(false)
    }

    // ----------------------------------------------------------- permissions

    private fun applyPermissions(policy: Policy, state: KeeperState, apps: List<ResolvedApp>, yours: Set<String>, report: Report) {
        // Your apps ask the normal way (WhatsApp, Teams and Zoom need the camera and microphone).
        // The built-in apps still get exactly what the policy gives them, locked.
        val prompts = state.setupPrompts || policy.userApps.playStore
        val mode = if (prompts) DevicePolicyManager.PERMISSION_POLICY_PROMPT else DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
        dpm.setPermissionPolicy(admin, mode)
        report.ok(
            "Permissions", "New permission requests",
            when {
                policy.userApps.playStore -> "Your apps ask the normal way"
                state.setupPrompts -> "Prompts allowed for setup"
                else -> "Denied automatically"
            },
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

        for ((pkg, perms) in wanted) {
            val label = labels[pkg]?.joinToString(" + ") ?: pkg
            var granted = 0
            val byHand = mutableListOf<String>()
            val others = mutableListOf<String>()
            for (perm in requestedRuntimePermissions(pkg)) {
                if (perm in perms) {
                    if (setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)) {
                        granted++
                    } else {
                        setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
                        byHand += perm.substringAfterLast('.')
                    }
                } else {
                    others += perm
                }
            }
            val denied = denyAll(pkg, others)
            report.ok("Permissions", label, "$granted granted, $denied denied")
            if (byHand.isNotEmpty()) {
                report.warn("Permissions", label, "Allow by hand once: " + byHand.joinToString())
            }
        }

        // Your apps: Keeper never locks their permissions. One it locked earlier (before the app
        // counted as yours) is unlocked, so the app can ask again.
        var unlocked = 0
        for (pkg in yours) {
            for (perm in requestedRuntimePermissions(pkg)) {
                val current = runCatching { dpm.getPermissionGrantState(admin, pkg, perm) }.getOrNull()
                if (current == DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED &&
                    setGrant(pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
                ) {
                    unlocked++
                }
            }
        }
        if (yours.isNotEmpty()) report.ok("Permissions", "Your apps", "Ask the normal way" + if (unlocked > 0) " ($unlocked unlocked)" else "")

        // Everything else on the phone: no camera, microphone, location or other sensors.
        // Hidden apps cannot run at all, so they are skipped to keep the pass quick.
        var blocked = 0
        for (pkg in installedPackages()) {
            if (pkg == self || pkg in allowed || pkg in yours || pkg in policy.sensorExceptions) continue
            if (runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)) continue
            blocked += denyAll(pkg, requestedRuntimePermissions(pkg).filter { it in policy.sensorPermissions })
        }
        report.ok("Permissions", "Everything else", "$blocked sensor permissions taken away")
    }

    /**
     * Denies and locks [perms] for [pkg]. The ones the app actually has are written to the ledger
     * first, with commit, so Remove lockdown can give them back even if this pass stops halfway.
     * Returns how many changed to denied.
     */
    private fun denyAll(pkg: String, perms: List<String>): Int {
        val pending = perms.filter { perm ->
            val current = runCatching { dpm.getPermissionGrantState(admin, pkg, perm) }.getOrNull()
            current != null && current != DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
        }
        if (pending.isEmpty()) return 0
        val had = pending.filter { pm.checkPermission(it, pkg) == PackageManager.PERMISSION_GRANTED }
        PermissionLedger.recordAll(ctx, had.map { pkg to it })
        return pending.count { setGrant(pkg, it, DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED) }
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
            report.ok("Kiosk mode", "Off", "Apps open normally. Keeper stays the home screen.")
            return
        }
        // Android Settings may open only inside a maintenance window that needs it: USB debugging,
        // USB file transfer (choosing "File transfer"), joining Wi-Fi, pairing Bluetooth.
        val settingsWindows = listOfNotNull(
            "USB debugging".takeIf { debuggingOpen(policy, state) },
            "USB file transfer".takeIf { usbTransferOpen(policy, state) },
            "joining Wi-Fi".takeIf { joiningWifi(policy, state) },
            "pairing Bluetooth".takeIf { pairingBluetooth(policy, state) },
        )
        val maintenance = settingsWindows.isNotEmpty()
        // Android's "Allow USB debugging?" prompt for a new PC belongs to the system UI, which kiosk
        // mode otherwise blocks. It may open while a PC matters: in debug mode (the adb escape hatch)
        // and while Admin's USB debugging window is open.
        val adbPrompt = (policy.debugMode || debuggingOpen(policy, state)) && isInstalled(SYSTEM_UI)
        val packages = LinkedHashSet<String>().apply {
            add(self)
            apps.forEach { app ->
                app.pkg?.let { add(it) }
                addAll(app.support)
            }
            addAll(policy.lockTaskExtras.filter { isInstalled(it) })
            if (maintenance) add("com.android.settings")
            if (adbPrompt) add(SYSTEM_UI)
            if (joiningWifi(policy, state)) addAll(policy.maintenance.wifiJoinHelpers.filter { isInstalled(it) })
            if (usbTransferOpen(policy, state)) addAll(policy.maintenance.usbTransferHelpers.filter { isInstalled(it) })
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
        if (maintenance) report.warn("Kiosk mode", "Android Settings", "May open while " + settingsWindows.joinToString(" and ") + " is open from Admin.")
        if (adbPrompt) {
            report.ok(
                "Kiosk mode", "USB debugging prompt",
                "Android's \"Allow USB debugging?\" prompt for a new PC may appear " +
                    if (policy.debugMode) "(debug mode)." else "until ${time(state.openUntil(Window.USB_DEBUGGING))}.",
            )
        }
    }

    // --------------------------------------------------------------- firewall

    private fun applyFirewall(policy: Policy, apps: List<ResolvedApp>, yours: Set<String>, state: KeeperState, report: Report) {
        val internet = apps.filter { it.online }.mapNotNull { it.pkg }.toMutableSet()
        // Google sign-in, push messages and Play Store downloads: always online, never a break.
        val systemParts = policy.userApps.onlineSystemParts.filter { isInstalled(it) }
        internet += systemParts
        // Your apps: online, with internet breaks.
        internet += yours
        // Google Maps is offline except while Admin's Maps switch is on. An offline-first map app
        // (CoMaps, Organic Maps) is online anyway, and the switch changes nothing for it.
        val maps = apps.firstOrNull { it.rule.role == "maps" }
        val mapsWindow = state.mapsOnline && maps?.pkg != null && !maps.online
        if (mapsWindow) maps?.pkg?.let { internet += it }
        // Cafe and hotel Wi-Fi often needs a sign-in page first; it may go online while joining.
        val signIn = if (joiningWifi(policy, state)) policy.maintenance.wifiJoinHelpers.filter { isInstalled(it) } else emptyList()
        internet += signIn
        FirewallConfig.save(ctx, internet, yours)
        dpm.setAlwaysOnVpnPackage(admin, self, true, internet)
        FirewallVpnService.reload(ctx)
        val builtIn = internet - yours - systemParts.toSet()
        report.ok(
            "Firewall", "Always on, lockdown",
            if (internet.isEmpty()) "No app has internet" else "Internet only for: " + builtIn.joinToString(),
        )
        if (systemParts.isNotEmpty()) report.ok("Firewall", "System parts online", systemParts.joinToString())
        if (yours.isNotEmpty()) report.ok("Firewall", "Your apps online", "${yours.size}, with internet breaks")
        if (mapsWindow) report.warn("Firewall", "Maps online", "Maps can download offline areas until ${time(state.openUntil(Window.MAPS_ONLINE))}.")
        if (maps?.online == true) report.ok("Firewall", "Maps", "Online only to download maps. It downloads the area you are in by itself on Wi-Fi.")
        if (signIn.isNotEmpty()) report.warn("Firewall", "Wi-Fi sign-in page", "May go online until ${time(state.openUntil(Window.JOIN_WIFI))}.")
    }

    // -------------------------------------------------------- background apps

    /**
     * The internet apps check and send in the background. Nobody can force-stop them or clear their
     * data, and Android never puts them in its "restricted" standby bucket. Deep sleep (Doze) is
     * separate: setup adds the Notifications app to Android's battery allowlist from the PC.
     */
    private fun applyBackgroundApps(apps: List<ResolvedApp>, report: Report) {
        val online = apps.filter { it.online }.mapNotNull { it.pkg }.distinct()
        dpm.setUserControlDisabledPackages(admin, online)
        report.ok("Background apps", "Cannot be stopped", if (online.isEmpty()) "None" else online.joinToString())

        // Uninstalling is open, so apps from Play Store can be removed. The apps Keeper keeps that
        // did not come with the phone (Notifications, Notes, Maps) cannot be. An app that is no longer
        // kept (an older Maps choice, say) can be uninstalled again.
        val keep = apps.mapNotNull { it.pkg }.toSet()
        val guarded = mutableListOf<String>()
        for (pkg in addedPackages()) {
            val want = pkg in keep
            if (runCatching { dpm.isUninstallBlocked(admin, pkg) }.getOrDefault(!want) != want) {
                runCatching { dpm.setUninstallBlocked(admin, pkg, want) }
            }
            if (want) guarded += pkg
        }
        report.ok("Background apps", "Cannot be uninstalled", if (guarded.isEmpty()) "None" else guarded.joinToString())
    }

    /** Installed apps that did not come with the phone. */
    private fun addedPackages(): List<String> =
        pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { it.packageName }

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

    private fun time(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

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
        // With Play Store open: installing from anywhere but Play Store stays locked.
        val UNKNOWN_SOURCE_KEYS = listOf("no_install_unknown_sources", "no_install_unknown_sources_globally")
        val LOCATION_KEYS = listOf("no_config_location")
        // Charging and USB-C headphones keep working; only files are blocked.
        val USB_KEYS = listOf("no_usb_file_transfer", "no_physical_media")
        val ANIMATION_KEYS = listOf(
            Settings.Global.WINDOW_ANIMATION_SCALE,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            Settings.Global.ANIMATOR_DURATION_SCALE,
        )
        const val SYSTEM_UI = "com.android.systemui"
        // How long Android keeps a PC allowed for USB debugging after its last connection; 0 is forever.
        const val ADB_ALLOWED_CONNECTION_TIME = "adb_allowed_connection_time"
        const val ADB_DEFAULT_CONNECTION_TIME = 604_800_000L // 7 days, Android's default

        // Restrictions newer than Android 13, by the API level that made them public. On an older
        // Android a missing one is a warning; any other restriction that is not active is a failure.
        val RESTRICTION_MIN_SDK = mapOf(
            "no_add_clone_profile" to 34,
            "no_grant_admin" to 34,
            "disallow_config_default_apps" to 34,
            "no_ultra_wideband_radio" to 34,
            "no_cellular_2g" to 34,
            "no_add_private_profile" to 35,
            "no_assist_content" to 35,
            "no_near_field_communication_radio" to 35,
            "no_sim_globally" to 35,
        )
    }
}

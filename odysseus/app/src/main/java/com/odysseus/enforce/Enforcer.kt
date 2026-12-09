package com.odysseus.enforce

import android.Manifest
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import com.odysseus.admin.OdysseusAdminReceiver
import com.odysseus.breaks.Breaks
import com.odysseus.firewall.FirewallConfig
import com.odysseus.firewall.FirewallVpnService
import com.odysseus.policy.Policy
import com.odysseus.policy.PolicyStore
import com.odysseus.receivers.UninstallResultReceiver
import com.odysseus.ui.HomeActivity

/**
 * Applies the policy through Android's device owner APIs. Odysseus does four things and leaves the
 * rest of the phone alone: it hides Samsung's own apps, removes blocked apps, keeps Brave the only
 * browser, and runs internet breaks. It also protects itself: it cannot be uninstalled (it is the
 * device owner), stopped or cleared, and the only way out is the reset PIN, which erases the phone.
 * Every step reports what worked, so testing on each phone shows exactly what that Android
 * version supports.
 */
class Enforcer(context: Context) {
    private val ctx = context.applicationContext
    private val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
    private val pm = ctx.packageManager
    private val admin: ComponentName = OdysseusAdminReceiver.component(ctx)
    private val self = ctx.packageName

    fun isDeviceOwner(): Boolean = dpm.isDeviceOwnerApp(self)

    // ------------------------------------------------------------------- apply

    fun applyAll(policy: Policy): Report {
        val report = Report()
        if (!isDeviceOwner()) {
            report.fail("Setup", "Device owner", "Odysseus is not the device owner yet. Run the setup command from the README.")
            return report
        }
        // A policy.json that could not be read: the pass goes on with the last good policy (or the
        // built-in fallback), and says so as a failure.
        PolicyStore.problem?.let { report.fail("Policy", "policy.json", it) }
        step(report, "Odysseus") { protectSelf(report) }
        step(report, "Restrictions") { applyRestrictions(policy, report) }
        step(report, "Packages") { sweepPackages(policy, report) }
        step(report, "Browser") { applyBrowser(policy, report) }
        step(report, "Permissions") { applyPermissions(report) }
        // After the sweep, so hidden and removed apps get no breaks.
        step(report, "Breaks") { applyBreaks(policy, report) }
        step(report, "Firewall") { applyFirewall(report) }
        step(report, "Home screen") { applyHome(report) }
        step(report, "Animations") { applyAnimations(policy, report) }
        return report
    }

    /**
     * Erases the phone and restarts it like new: the only way out of Odysseus. Returns why it
     * failed, or never returns. Factory reset is locked in Settings outside debug mode; Odysseus
     * set that lock itself, so it lifts it first in case Android would hold it against a wipe.
     */
    fun resetPhone(): String? {
        if (!isDeviceOwner()) return "Odysseus is not the device owner."
        runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET) }
        return runCatching {
            // Android 14 and newer: a device owner erases with wipeDevice; wipeData refuses.
            if (Build.VERSION.SDK_INT >= 34) dpm.wipeDevice(0) else dpm.wipeData(0)
        }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
    }

    /** Undo everything and stop being device owner. Testing only: the adb escape hatch, in debug mode. */
    fun unlockPhone(policy: Policy): Report {
        val report = Report()
        if (!isDeviceOwner()) {
            report.warn("Remove", "Device owner", "Odysseus is not the device owner, nothing to remove.")
            return report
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
        step(report, "Odysseus") {
            dpm.setUserControlDisabledPackages(admin, emptyList())
            report.ok("Odysseus", "Can be stopped and cleared again")
        }
        step(report, "Restrictions") {
            val keys = dpm.getUserRestrictions(admin).keySet().toSet()
            keys.forEach { key -> runCatching { dpm.clearUserRestriction(admin, key) } }
            report.ok("Restrictions", "Cleared", "${keys.size}")
        }
        step(report, "Packages") {
            var restored = 0
            for (pkg in installedPackages()) {
                if (isHidden(pkg) && runCatching { dpm.setApplicationHidden(admin, pkg, false) }.getOrDefault(false)) restored++
                if (isSuspended(pkg)) runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), false) }
            }
            report.ok("Packages", "Apps shown again", "$restored")
        }
        step(report, "Home screen") {
            dpm.clearPackagePersistentPreferredActivities(admin, self)
            report.ok("Home screen", "Released")
        }
        step(report, "Animations") {
            if (canWriteSecureSettings()) {
                ANIMATION_KEYS.forEach { runCatching { Settings.Global.putFloat(ctx.contentResolver, it, 1f) } }
                report.ok("Animations", "Back to normal")
            }
        }
        step(report, "Device owner") {
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(self)
            report.ok("Device owner", "Removed", "Odysseus can now be uninstalled like any app.")
        }
        return report
    }

    // ------------------------------------------------------------ self, restrictions

    /**
     * A device owner cannot be uninstalled or switched off. Force stop and Clear storage are off too:
     * clearing Odysseus's data would forget the lock and the PIN.
     */
    private fun protectSelf(report: Report) {
        dpm.setUserControlDisabledPackages(admin, listOf(self))
        report.ok("Odysseus", "Cannot be uninstalled, stopped or cleared", "The only way out is the reset PIN, which erases the phone.")
    }

    private fun applyRestrictions(policy: Policy, report: Report) {
        val wanted = LinkedHashSet<String>()
        wanted += policy.restrictions
        if (!policy.debugMode) wanted += policy.restrictionsOutsideDebug
        // Lift anything Odysseus set before that the policy no longer wants.
        for (key in dpm.getUserRestrictions(admin).keySet().toSet() - wanted) {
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
        if (policy.debugMode) {
            report.warn("Restrictions", "Debug mode", "USB debugging, factory reset from Settings and safe mode stay available while testing.")
        }
    }

    // -------------------------------------------------------------- packages

    /** What a pass does with one package. */
    private sealed interface Fate {
        /** Blocked: uninstalled, or hidden if it came with the phone. */
        data class Remove(val reason: String) : Fate

        /** One of Samsung's own apps that does not stay. */
        data object HideSamsung : Fate

        /** Everything else: visible and untouched (shown again if an earlier pass hid it). */
        data object Show : Fate
    }

    /** What the sweep needs to know about the phone, read once per pass. */
    private inner class Phone(policy: Policy) {
        /** Packages with an app icon, hidden ones included, so a hidden app keeps counting as one. */
        val withIcon = iconPackages(includeHidden = true)
        val browsers = webLinkPackages() intersect withIcon
        val keptSamsung = keptSamsungApps(policy)
    }

    private fun fate(policy: Policy, pkg: String, phone: Phone): Fate {
        if (pkg == self || pkg in CORE) return Fate.Show
        blockReason(policy, pkg, phone.browsers)?.let { return Fate.Remove(it) }
        val samsung = policy.samsungApps
        if (samsung.isSamsung(pkg) && pkg !in phone.keptSamsung && (pkg in phone.withIcon || pkg in samsung.alsoHide)) {
            return Fate.HideSamsung
        }
        return Fate.Show
    }

    private fun sweepPackages(policy: Policy, report: Report) {
        val phone = Phone(policy)
        val samsungHidden = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val shownAgain = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (pkg in installedPackages()) {
            val hidden = isHidden(pkg)
            when (val fate = fate(policy, pkg, phone)) {
                is Fate.Remove -> {
                    // An app someone installed is uninstalled; one that came with the phone is hidden.
                    if (!hidden) {
                        if (cameWithPhone(pkg)) {
                            if (!hideOrSuspend(pkg)) failed += pkg
                        } else {
                            removeBlocked(pkg)
                        }
                    }
                    removed += "$pkg (${fate.reason})"
                }
                Fate.HideSamsung -> {
                    if (hidden || hideOrSuspend(pkg)) samsungHidden += pkg else failed += pkg
                }
                Fate.Show -> {
                    if (hidden && runCatching { dpm.setApplicationHidden(admin, pkg, false) }.getOrDefault(false)) shownAgain += pkg
                    if (isSuspended(pkg)) runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), false) }
                }
            }
        }
        report.ok(
            "Packages", "Samsung apps hidden",
            if (samsungHidden.isEmpty()) "None on this phone" else "${samsungHidden.size}: " + samsungHidden.sorted().joinToString(),
        )
        val kept = phone.keptSamsung.filter { isInstalled(it) }
        if (kept.isNotEmpty()) report.ok("Packages", "Samsung apps kept", kept.sorted().joinToString())
        report.ok("Packages", "Blocked apps", if (removed.isEmpty()) "None on this phone" else "${removed.size} removed or hidden")
        removed.forEach { report.ok("Packages", "Blocked", it) }
        shownAgain.forEach { report.ok("Packages", "Shown again", it) }
        failed.forEach { report.fail("Packages", it, "Could not hide or suspend") }
    }

    /**
     * What the first lock will hide or remove on this phone, by name, for the review screen: so
     * anything worth keeping from those apps can be saved first.
     */
    fun preview(policy: Policy): List<String> {
        val phone = Phone(policy)
        return installedPackages()
            .filter { pkg -> !isHidden(pkg) && fate(policy, pkg, phone) != Fate.Show && pkg in phone.withIcon }
            .map { label(it) }
            .distinct()
            .sortedBy { it.lowercase() }
    }

    /** The Samsung apps that stay, worked out from the policy and the phone's default apps. */
    private fun keptSamsungApps(policy: Policy): Set<String> {
        val samsung = policy.samsungApps
        val dialer = defaultDialer()
        val sms = defaultSms()
        fun notSamsung(pkg: String?) = pkg != null && !samsung.isSamsung(pkg) && isVisibleAndOn(pkg)
        return samsung.kept(defaultApps()) { replacement ->
            when (replacement) {
                "default:dialer" -> notSamsung(dialer)
                "default:sms" -> notSamsung(sms)
                else -> isVisibleAndOn(replacement)
            }
        }
    }

    /** The phone's default apps now: Phone, Messages, the keyboard, and the launchers it came with (they draw recents). */
    private fun defaultApps(): Set<String> = buildSet {
        defaultDialer()?.let { add(it) }
        defaultSms()?.let { add(it) }
        currentInputMethodPackage()?.let { add(it) }
        addAll(preinstalledHomePackages())
    }

    private fun defaultDialer(): String? = ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
    private fun defaultSms(): String? = runCatching { Telephony.Sms.getDefaultSmsPackage(ctx) }.getOrNull()

    /** The default Phone and Messages apps, so a pass can tell when they changed (Android sends no broadcast Odysseus can hear). */
    fun defaultsKey(): String = "${defaultDialer()}|${defaultSms()}"

    private fun preinstalledHomePackages(): Set<String> =
        pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()),
        ).map { it.activityInfo.packageName }.toSet()

    // ------------------------------------------------------------- blocklist

    /**
     * Checks one package the moment it is installed or updated, before the full pass that follows.
     * A blocked app is paused at once and uninstalled (or hidden, if it came with the phone).
     * Returns why, or null when it may stay.
     */
    fun guard(policy: Policy, pkg: String): String? {
        if (!isDeviceOwner() || !isInstalled(pkg) || pkg == self || pkg in CORE) return null
        val browsers = webLinkPackages(pkg) intersect iconPackages(includeHidden = true, pkg = pkg)
        val reason = blockReason(policy, pkg, browsers) ?: return null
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
     * own sites only. [pkg] limits the check to one app. Only apps with an icon count as browsers
     * (the sweep intersects), so a system part with a catch-all link filter is never removed.
     */
    private fun webLinkPackages(pkg: String? = null): Set<String> {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://odysseus-check.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        pkg?.let { probe.setPackage(it) }
        // Hidden apps count too, so a browser hidden earlier stays a browser.
        val flags = PackageManager.MATCH_ALL.toLong() or PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()
        return pm.queryIntentActivities(probe, PackageManager.ResolveInfoFlags.of(flags))
            .map { it.activityInfo.packageName }
            .toSet()
    }

    private fun hideOrSuspend(pkg: String): Boolean {
        if (runCatching { dpm.setApplicationHidden(admin, pkg, true) }.getOrDefault(false)) return true
        return runCatching { dpm.setPackagesSuspended(admin, arrayOf(pkg), true).isEmpty() }.getOrDefault(false)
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

    // ----------------------------------------------------------- permissions

    /** Every app asks for permissions the normal way. Odysseus gives itself the two that breaks need. */
    private fun applyPermissions(report: Report) {
        dpm.setPermissionPolicy(admin, DevicePolicyManager.PERMISSION_POLICY_PROMPT)
        report.ok("Permissions", "Apps ask the normal way")
        // Notices about breaks, and seeing when a call is on (a call ends every break).
        setGrant(self, Manifest.permission.POST_NOTIFICATIONS)
        setGrant(self, Manifest.permission.READ_PHONE_STATE)
    }

    private fun setGrant(pkg: String, perm: String): Boolean =
        runCatching { dpm.setPermissionGrantState(admin, pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) }.getOrDefault(false)

    // ---------------------------------------------------------- breaks, firewall

    /**
     * Picks the apps that get internet breaks: every app with an icon that uses the internet, except
     * the exempt ones, the default Phone and Messages apps, and Odysseus. The firewall service runs
     * the breaks themselves.
     */
    private fun applyBreaks(policy: Policy, report: Report) {
        val b = policy.breaks
        val apps = if (b.enabled) breakApps(policy) else emptySet()
        FirewallConfig.save(ctx, apps)
        val problem = Breaks.problem(ctx)
        when {
            !b.enabled -> report.ok("Breaks", "Internet breaks", "Off by policy")
            problem != null -> report.fail("Breaks", "Internet breaks", problem)
            else -> report.ok(
                "Breaks", "Internet breaks",
                "After ${b.useMinutes} min in one app, ${b.breakMinutes} min without internet while it is on screen. " +
                    "Never during a call. The count starts over after ${b.resetAfterMinutes} min away.",
            )
        }
        if (b.enabled) report.ok("Breaks", "Apps with breaks", if (apps.isEmpty()) "None" else "${apps.size}: " + apps.sorted().joinToString())
    }

    private fun breakApps(policy: Policy): Set<String> {
        val exempt = policy.breaks.exempt + setOfNotNull(self, defaultDialer(), defaultSms())
        return iconPackages(includeHidden = false).filter { it !in exempt && usesInternet(it) && !isSuspended(it) }.toSet()
    }

    /**
     * The firewall is an always-on VPN that holds only the app on a break (or, without usage access,
     * every app that gets breaks). Every other app goes around it to the network as normal, so
     * "Block connections without VPN" is off. Always-on keeps it running from boot, and no other VPN can take its place.
     */
    private fun applyFirewall(report: Report) {
        dpm.setAlwaysOnVpnPackage(admin, self, false)
        FirewallVpnService.reload(ctx)
        report.ok("Firewall", "Always on, for breaks only", "It holds only an app on a break. Every other app uses the network as normal.")
    }

    // ---------------------------------------------------------- home, animations

    private fun applyHome(report: Report) {
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        dpm.addPersistentPreferredActivity(admin, filter, ComponentName(ctx, HomeActivity::class.java))
        report.ok("Home screen", "Odysseus is the home screen")
    }

    /** Granted once from the PC (adb shell pm grant ...); a device owner cannot grant it to itself. */
    private fun canWriteSecureSettings(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Android's three animation speeds at zero: screens, transitions and in-app motion are instant everywhere. */
    private fun applyAnimations(policy: Policy, report: Report) {
        if (policy.animations) return report.ok("Animations", "Left as the phone has them")
        if (canWriteSecureSettings()) {
            ANIMATION_KEYS.forEach { runCatching { Settings.Global.putFloat(ctx.contentResolver, it, 0f) } }
        }
        val off = ANIMATION_KEYS.all { Settings.Global.getFloat(ctx.contentResolver, it, 1f) == 0f }
        if (off) {
            report.ok("Animations", "Off everywhere", "Screens open and close at once, in every app.")
        } else {
            report.warn(
                "Animations", "Still on",
                "Odysseus needs one permission, given from the PC: adb shell pm grant $self android.permission.WRITE_SECURE_SETTINGS",
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    fun isInstalled(pkg: String): Boolean = applicationInfo(pkg)?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 } ?: false

    /** Installed, not hidden and switched on. */
    private fun isVisibleAndOn(pkg: String): Boolean = try {
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun isHidden(pkg: String): Boolean = runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)
    private fun isSuspended(pkg: String): Boolean = runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)

    private fun applicationInfo(pkg: String): ApplicationInfo? = try {
        pm.getApplicationInfo(
            pkg,
            PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        )
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun label(pkg: String): String =
        applicationInfo(pkg)?.let { pm.getApplicationLabel(it).toString() } ?: pkg

    private fun installedPackages(): List<String> =
        pm.getInstalledApplications(
            PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()),
        )
            .filter { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
            .map { it.packageName }

    /** Packages with an app icon. [includeHidden]: hidden ones too. [pkg] limits the check to one app. */
    private fun iconPackages(includeHidden: Boolean, pkg: String? = null): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pkg?.let { intent.setPackage(it) }
        var flags = PackageManager.MATCH_ALL.toLong()
        if (includeHidden) flags = flags or PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()
        return pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags))
            .map { it.activityInfo.packageName }
            .toSet()
    }

    private fun usesInternet(pkg: String): Boolean = try {
        val info = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        info.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
    } catch (e: PackageManager.NameNotFoundException) {
        false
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
        /** Never hidden or removed, whatever the policy says. */
        val CORE = setOf("android", "com.android.systemui", "com.android.settings", "com.android.vending", "com.google.android.gms")

        val ANIMATION_KEYS = listOf(
            Settings.Global.WINDOW_ANIMATION_SCALE,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            Settings.Global.ANIMATOR_DURATION_SCALE,
        )

        // Restrictions newer than Android 13, by the API level that made them public. On an older
        // Android a missing one is a warning; any other restriction that is not active is a failure.
        val RESTRICTION_MIN_SDK = mapOf(
            "no_add_clone_profile" to 34,
            "no_add_private_profile" to 35,
        )
    }
}

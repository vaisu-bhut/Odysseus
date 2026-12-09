package com.rajadi.lockdown.policy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * One allowed app. The first installed package in [packages] wins. If none is installed, [find]
 * looks the app up the standard Android way, so the same policy works on any phone brand.
 */
data class AppRule(
    val role: String,
    val label: String,
    val packages: List<String>,
    /**
     * Fallbacks, tried in order: "default:dialer", "default:sms", "category:<intent category>",
     * "action:<intent action>". Category and action lookups only accept apps that came with the phone.
     */
    val find: List<String>,
    /** Helper packages the app needs to work, for example the in-call screen for Phone. */
    val support: List<String>,
    /** Runtime permissions this app gets. Every other runtime permission it asks for is denied. */
    val permissions: Set<String>,
    /** True only for the apps that may reach the internet, whichever package is picked. */
    val internet: Boolean,
    /**
     * Packages of this role that may reach the internet even though [internet] is false
     * ("internet": [...] in policy.json). Used for Maps: the offline-first map apps go online
     * only to download maps, while Google Maps stays offline.
     */
    val internetPackages: Set<String>,
    val showOnHome: Boolean,
) {
    /** True when [pkg], picked for this role, may reach the internet. */
    fun isOnline(pkg: String): Boolean = internet || pkg in internetPackages
}

/** "wifi" in policy.json: false, "saved" or true. */
enum class WifiMode {
    /** Off and locked off. */
    OFF,

    /** On, but only for networks joined from Admin (PIN). Nobody can add or change a network otherwise. */
    SAVED,

    /** Left as the phone has it. */
    ALLOWED,
}

/** "bluetooth" in policy.json: false, "safe-list" or true. */
enum class BluetoothMode {
    /** Off and locked off. */
    OFF,

    /**
     * On, for the devices paired from Admin (PIN) only. Pairing, file sharing and Bluetooth settings
     * are locked. If any other device connects, Bluetooth switches off and Admin shows which one.
     */
    SAFE_LIST,

    /** Left as the phone has it. */
    ALLOWED,
}

data class Radios(
    val wifi: WifiMode,
    val bluetooth: BluetoothMode,
    val nfc: Boolean,
    val location: Boolean,
)

/**
 * The USB port. Charging and USB-C headphones always work. [fileTransfer] false: a PC cannot
 * copy files to or from the phone. [drives] false: USB sticks and memory cards do not mount.
 * Admin's "USB file transfer" window (PIN) lifts both for a short time.
 */
data class Usb(val fileTransfer: Boolean, val drives: Boolean)

/**
 * Short maintenance windows opened from Admin with the PIN. Each closes by itself after the
 * minutes given here, so nothing can be left open by mistake.
 */
data class Maintenance(
    val minutes: Map<String, Int>,
    /** May open while joining a Wi-Fi network (the sign-in page of cafe and hotel Wi-Fi); let through the firewall for that time. */
    val wifiJoinHelpers: List<String>,
    /** May open while USB file transfer is on (the phone's "allow access to phone data" prompt). */
    val usbTransferHelpers: List<String>,
) {
    fun minutesFor(window: String, default: Int): Int = minutes[window]?.takeIf { it in 1..24 * 60 } ?: default
}

/**
 * Apps you add yourself ("userApps" in policy.json). With [playStore] on, Play Store stays open and
 * anything from it installs, except what the [Blocklist] names; installing from anywhere else stays
 * locked. Your apps show on the home screen, reach the internet (with [Breaks]) and ask for
 * permissions the normal way. [preinstalled]: apps that came with the phone but count as yours
 * (Gmail, Meet). [onlineSystemParts]: system parts with no screen of their own that always reach
 * the internet: Google sign-in, Play Store downloads, and the push messages every app's
 * notifications arrive by. They never get breaks.
 */
data class UserApps(
    val playStore: Boolean,
    val preinstalled: Set<String>,
    val onlineSystemParts: Set<String>,
)

/**
 * What may never be on the phone ("blocked" in policy.json). [packages]: exact package names, or a
 * family ending in ".*" (com.instagram.* catches Instagram, Instagram Lite and Threads).
 * [games]: every app that says it is a game. [onlyBrowser]: the one browser allowed; any other app
 * that opens every web link is a browser and is blocked. [sites]: blocked inside that browser.
 */
data class Blocklist(
    val packages: List<String>,
    val games: Boolean,
    val onlyBrowser: String?,
    val sites: List<String>,
) {
    /**
     * Why [pkg] may not be on the phone, or null when it may. [isGame]: Android lists it as a game.
     * [opensAnyWebLink]: it opens links to any website, which only browsers do.
     */
    fun reason(pkg: String, isGame: Boolean, opensAnyWebLink: Boolean): String? = when {
        packages.any { matches(it, pkg) } -> "on the blocklist"
        games && isGame -> "a game"
        onlyBrowser != null && opensAnyWebLink && pkg != onlyBrowser -> "a browser"
        else -> null
    }

    companion object {
        val NONE = Blocklist(emptyList(), games = false, onlyBrowser = null, sites = emptyList())

        /** "com.instagram.*" matches com.instagram and everything under it; anything else must match exactly. */
        fun matches(pattern: String, pkg: String): Boolean =
            if (pattern.endsWith(".*")) {
                val family = pattern.dropLast(2)
                pkg == family || pkg.startsWith("$family.")
            } else {
                pkg == pattern
            }
    }
}

/**
 * Internet breaks ("breaks" in policy.json). After [useMinutes] of using one of your apps without a
 * pause, it gets a [breakMinutes] break: while it is on screen it cannot reach the internet. It stays
 * online in the background, so calls and messages still come in. The count starts over once the app
 * has been away [resetAfterMinutes]. A call (any app, or the phone) ends every break and pauses the count.
 */
data class Breaks(
    val enabled: Boolean,
    val useMinutes: Int,
    val breakMinutes: Int,
    val resetAfterMinutes: Int,
) {
    companion object {
        val OFF = Breaks(enabled = false, useMinutes = 25, breakMinutes = 5, resetAfterMinutes = 5)
    }
}

data class Policy(
    val version: Int,
    val debugMode: Boolean,
    val lockTask: Boolean,
    val grayscaleIcons: Boolean,
    /** false: Android's animations are switched off for the whole phone (instant screens). */
    val animations: Boolean,
    val radios: Radios,
    val usb: Usb,
    val apps: List<AppRule>,
    val keepEnabled: Set<String>,
    val alwaysHide: Set<String>,
    val lockTaskExtras: List<String>,
    val sensorPermissions: Set<String>,
    val sensorExceptions: Set<String>,
    val restrictions: List<String>,
    val restrictionsOutsideDebug: List<String>,
    val maintenance: Maintenance,
    val userApps: UserApps = UserApps(playStore = false, preinstalled = emptySet(), onlineSystemParts = emptySet()),
    val blocked: Blocklist = Blocklist.NONE,
    val breaks: Breaks = Breaks.OFF,
)

object PolicyParser {
    fun parse(text: String): Policy {
        val root = JSONObject(text)
        val radios = root.optJSONObject("radios") ?: JSONObject()
        val maintenance = root.optJSONObject("maintenance") ?: JSONObject()
        val minutes = maintenance.optJSONObject("minutes") ?: JSONObject()
        val usb = root.optJSONObject("usb") ?: JSONObject()
        return Policy(
            version = root.optInt("version", 1),
            debugMode = root.optBoolean("debugMode", true),
            lockTask = root.optBoolean("lockTask", true),
            grayscaleIcons = root.optBoolean("grayscaleIcons", true),
            animations = root.optBoolean("animations", false),
            radios = Radios(
                wifi = when (val v = radios.opt("wifi")) {
                    true -> WifiMode.ALLOWED
                    "saved" -> WifiMode.SAVED
                    false, null -> WifiMode.OFF
                    else -> throw IllegalArgumentException("radios.wifi must be false, \"saved\" or true, not $v")
                },
                bluetooth = when (val v = radios.opt("bluetooth")) {
                    true -> BluetoothMode.ALLOWED
                    "safe-list" -> BluetoothMode.SAFE_LIST
                    false, null -> BluetoothMode.OFF
                    else -> throw IllegalArgumentException("radios.bluetooth must be false, \"safe-list\" or true, not $v")
                },
                nfc = radios.optBoolean("nfc", false),
                location = radios.optBoolean("location", true),
            ),
            usb = Usb(
                fileTransfer = usb.optBoolean("fileTransfer", false),
                drives = usb.optBoolean("drives", false),
            ),
            maintenance = Maintenance(
                minutes = minutes.keys().asSequence().associateWith { minutes.optInt(it, 0) },
                wifiJoinHelpers = maintenance.strings("wifiJoinHelpers"),
                usbTransferHelpers = maintenance.strings("usbTransferHelpers"),
            ),
            apps = root.getJSONArray("apps").objects().map { app ->
                // true, false, or a list of the role's packages that may go online.
                val internet = app.opt("internet")
                if (internet != null && internet !is Boolean && internet !is JSONArray) {
                    throw IllegalArgumentException("apps[].internet must be true, false or a list of packages, not $internet")
                }
                AppRule(
                    role = app.getString("role"),
                    label = app.getString("label"),
                    packages = app.strings("packages"),
                    find = app.strings("find"),
                    support = app.strings("support"),
                    permissions = app.strings("permissions").toSet(),
                    internet = internet == true,
                    internetPackages = if (internet is JSONArray) app.strings("internet").toSet() else emptySet(),
                    showOnHome = app.optBoolean("showOnHome", true),
                )
            },
            keepEnabled = root.strings("keepEnabled").toSet(),
            alwaysHide = root.strings("alwaysHide").toSet(),
            lockTaskExtras = root.strings("lockTaskExtras"),
            sensorPermissions = root.strings("sensorPermissions").toSet(),
            sensorExceptions = root.strings("sensorExceptions").toSet(),
            restrictions = root.strings("restrictions"),
            restrictionsOutsideDebug = root.strings("restrictionsOutsideDebug"),
            userApps = (root.optJSONObject("userApps") ?: JSONObject()).let { u ->
                UserApps(
                    playStore = u.optBoolean("playStore", false),
                    preinstalled = u.strings("preinstalled").toSet(),
                    onlineSystemParts = u.strings("onlineSystemParts").toSet(),
                )
            },
            blocked = (root.optJSONObject("blocked") ?: JSONObject()).let { b ->
                Blocklist(
                    packages = b.strings("packages"),
                    games = b.optBoolean("games", false),
                    onlyBrowser = b.optString("onlyBrowser", "").ifBlank { null },
                    sites = b.strings("sites"),
                )
            },
            breaks = root.optJSONObject("breaks")?.let { b ->
                Breaks(
                    enabled = b.optBoolean("enabled", true),
                    useMinutes = b.minutes("useMinutes", 25),
                    breakMinutes = b.minutes("breakMinutes", 5),
                    resetAfterMinutes = b.minutes("resetAfterMinutes", 5),
                )
            } ?: Breaks.OFF,
        )
    }

    /** A whole number of minutes from 1 to 24 hours. */
    private fun JSONObject.minutes(key: String, default: Int): Int {
        val value = optInt(key, default)
        if (value !in 1..24 * 60) throw IllegalArgumentException("breaks.$key must be 1 to 1440 minutes, not $value")
        return value
    }

    private fun JSONObject.strings(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return List(array.length()) { array.getString(it) }
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
}

/**
 * Loads the policy bundled in assets/policy.json. It never throws: the home screen, the boot pass
 * and the adb escape hatch all start here. A policy.json that cannot be read (the build checks it,
 * so this needs a bad file to get past that) is replaced by the last one that was read on this
 * phone, or by [FallbackPolicy] if there is none, and [problem] says so for the next report.
 */
object PolicyStore {
    private const val PREFS = "keeper_policy"
    private const val KEY_LAST_GOOD = "last_good"

    @Volatile
    private var cached: Policy? = null

    /** Why policy.json could not be used, and what is used instead; null when it was read. */
    @Volatile
    var problem: String? = null
        private set

    fun get(context: Context): Policy =
        cached ?: synchronized(this) {
            cached ?: load(context.applicationContext).also { cached = it }
        }

    private fun load(context: Context): Policy {
        val prefs = runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull()
        val text = runCatching { context.assets.open("policy.json").bufferedReader().use { it.readText() } }
        val parsed = text.mapCatching { PolicyParser.parse(it) }
        parsed.getOrNull()?.let { policy ->
            val good = text.getOrNull()
            runCatching { if (prefs != null && good != null && prefs.getString(KEY_LAST_GOOD, null) != good) prefs.edit().putString(KEY_LAST_GOOD, good).commit() }
            problem = null
            return policy
        }
        val error = parsed.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "unknown error"
        val lastGood = runCatching { prefs?.getString(KEY_LAST_GOOD, null)?.let { PolicyParser.parse(it) } }.getOrNull()
        problem = "policy.json could not be read: $error. " +
            if (lastGood != null) "Using the last good policy." else "Using the built-in fallback: Phone, Messages, Contacts and Clock only."
        return lastGood ?: FallbackPolicy.policy
    }
}

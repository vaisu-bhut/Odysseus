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
    /** True only for the apps that may reach the internet. */
    val internet: Boolean,
    val showOnHome: Boolean,
)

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
                AppRule(
                    role = app.getString("role"),
                    label = app.getString("label"),
                    packages = app.strings("packages"),
                    find = app.strings("find"),
                    support = app.strings("support"),
                    permissions = app.strings("permissions").toSet(),
                    internet = app.optBoolean("internet", false),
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
        )
    }

    private fun JSONObject.strings(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return List(array.length()) { array.getString(it) }
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
}

/** Loads the policy bundled in assets/policy.json. */
object PolicyStore {
    @Volatile
    private var cached: Policy? = null

    fun get(context: Context): Policy =
        cached ?: synchronized(this) {
            cached ?: load(context).also { cached = it }
        }

    private fun load(context: Context): Policy =
        context.assets.open("policy.json").bufferedReader().use { PolicyParser.parse(it.readText()) }
}

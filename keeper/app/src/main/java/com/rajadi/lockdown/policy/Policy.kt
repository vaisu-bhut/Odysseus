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

data class Radios(
    val wifi: Boolean,
    val bluetooth: Boolean,
    val nfc: Boolean,
    val location: Boolean,
)

data class Policy(
    val version: Int,
    val debugMode: Boolean,
    val lockTask: Boolean,
    val grayscaleIcons: Boolean,
    val radios: Radios,
    val apps: List<AppRule>,
    val keepEnabled: Set<String>,
    val alwaysHide: Set<String>,
    val lockTaskExtras: List<String>,
    val sensorPermissions: Set<String>,
    val sensorExceptions: Set<String>,
    val restrictions: List<String>,
    val restrictionsOutsideDebug: List<String>,
)

object PolicyParser {
    fun parse(text: String): Policy {
        val root = JSONObject(text)
        val radios = root.optJSONObject("radios") ?: JSONObject()
        return Policy(
            version = root.optInt("version", 1),
            debugMode = root.optBoolean("debugMode", true),
            lockTask = root.optBoolean("lockTask", true),
            grayscaleIcons = root.optBoolean("grayscaleIcons", true),
            radios = Radios(
                wifi = radios.optBoolean("wifi", false),
                bluetooth = radios.optBoolean("bluetooth", false),
                nfc = radios.optBoolean("nfc", false),
                location = radios.optBoolean("location", true),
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

package com.odysseus.policy

import android.content.Context
import org.json.JSONObject

/**
 * Samsung's own apps ("samsungApps" in policy.json). Every app with an icon whose package is in
 * [families] is hidden, except the ones [kept] works out. [alsoHide]: Samsung parts with no icon
 * that still open by themselves (Bixby on the side key, Samsung Free). Phones of other brands have
 * none of these packages, so nothing is hidden there.
 */
data class SamsungApps(
    val families: List<String>,
    /** Always stay (Camera: Google's camera app does not run on Samsung phones). */
    val keep: Set<String>,
    /**
     * Each stays until one of its replacements is installed and switched on. A replacement is a
     * package name, or "default:dialer" / "default:sms": an app that is not Samsung's has been made
     * the default Phone or Messages app. A hidden Clock would not ring its alarms, so it waits for
     * Google's Clock.
     */
    val untilReplaced: Map<String, List<String>>,
    /** What a kept app needs to work (Camera opens its photos in Gallery). Kept along with it. */
    val needs: Map<String, List<String>>,
    val alsoHide: Set<String>,
) {
    fun isSamsung(pkg: String): Boolean = families.any { Blocklist.matches(it, pkg) }

    /**
     * The Samsung apps that stay. [defaults]: the phone's default apps right now (dialer, SMS app,
     * keyboard, launcher); a Samsung one stays while it is the default. [replaced]: whether one
     * replacement from [untilReplaced] is in place.
     */
    fun kept(defaults: Set<String>, replaced: (String) -> Boolean): Set<String> {
        val kept = LinkedHashSet<String>()
        kept += keep
        kept += defaults.filter { isSamsung(it) }
        untilReplaced.forEach { (pkg, replacements) -> if (replacements.none(replaced)) kept += pkg }
        // What a kept app needs stays too, and what that needs, and so on.
        val queue = ArrayDeque(kept.toList())
        while (queue.isNotEmpty()) {
            needs[queue.removeFirst()]?.forEach { if (kept.add(it)) queue += it }
        }
        return kept
    }

    companion object {
        val NONE = SamsungApps(emptyList(), emptySet(), emptyMap(), emptyMap(), emptySet())
    }
}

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
 * Internet breaks ("breaks" in policy.json). After [useMinutes] in one app without a pause, it gets
 * a [breakMinutes] break: while it is on screen it cannot reach the internet. It stays online in
 * the background, so calls and messages still come in. The count starts over once the app has been
 * away [resetAfterMinutes]. A call (any app, or the phone) ends every break and pauses the count.
 * Every app with an icon that uses the internet gets breaks, except [exempt], the default Phone and
 * Messages apps, and Odysseus.
 */
data class Breaks(
    val enabled: Boolean,
    val useMinutes: Int,
    val breakMinutes: Int,
    val resetAfterMinutes: Int,
    val exempt: Set<String>,
) {
    companion object {
        val OFF = Breaks(enabled = false, useMinutes = 25, breakMinutes = 5, resetAfterMinutes = 5, exempt = emptySet())
    }
}

data class Policy(
    val version: Int,
    /** true while testing: USB debugging, factory reset from Settings and safe mode stay, and adb can unlock. */
    val debugMode: Boolean,
    val grayscaleIcons: Boolean,
    /** false: Android's animations are switched off for the whole phone (instant screens). */
    val animations: Boolean,
    val samsungApps: SamsungApps,
    val blocked: Blocklist,
    val breaks: Breaks,
    val restrictions: List<String>,
    val restrictionsOutsideDebug: List<String>,
)

object PolicyParser {
    fun parse(text: String): Policy {
        val root = JSONObject(text)
        return Policy(
            version = root.optInt("version", 1),
            debugMode = root.optBoolean("debugMode", true),
            grayscaleIcons = root.optBoolean("grayscaleIcons", true),
            animations = root.optBoolean("animations", false),
            samsungApps = root.optJSONObject("samsungApps")?.let { s ->
                SamsungApps(
                    families = s.strings("families"),
                    keep = s.strings("keep").toSet(),
                    untilReplaced = s.lists("untilReplaced"),
                    needs = s.lists("needs"),
                    alsoHide = s.strings("alsoHide").toSet(),
                )
            } ?: SamsungApps.NONE,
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
                    exempt = b.strings("exempt").toSet(),
                )
            } ?: Breaks.OFF,
            restrictions = root.strings("restrictions"),
            restrictionsOutsideDebug = root.strings("restrictionsOutsideDebug"),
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

    /** { "name": ["a", "b"], ... } */
    private fun JSONObject.lists(key: String): Map<String, List<String>> {
        val map = optJSONObject(key) ?: return emptyMap()
        return map.keys().asSequence().associateWith { map.strings(it) }
    }
}

/**
 * Loads the policy bundled in assets/policy.json. It never throws: the home screen, the boot pass
 * and the adb escape hatch all start here. A policy.json that cannot be read (the build checks it,
 * so this needs a bad file to get past that) is replaced by the last one that was read on this
 * phone, or by [FallbackPolicy] if there is none, and [problem] says so for the next report.
 */
object PolicyStore {
    private const val PREFS = "odysseus_policy"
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
            if (lastGood != null) "Using the last good policy." else "Using the built-in fallback policy."
        return lastGood ?: FallbackPolicy.policy
    }
}

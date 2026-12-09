package com.rajadi.lockdown.breaks

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.rajadi.lockdown.R
import com.rajadi.lockdown.firewall.FirewallConfig
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.state.KeeperState
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Internet breaks on the phone: runs [BreakRule] on what is on screen, and says which app the
 * firewall must cut off right now. The firewall service calls [tick] every few seconds while the
 * screen is on. The clocks are saved, so a Keeper restart does not reset them; a phone restart does.
 */
object Breaks {
    private const val PREFS = "keeper_breaks"
    private const val KEY_STATE = "state"
    private const val CHANNEL = "breaks"
    private const val SAVE_EVERY = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var rule: BreakRule? = null
    private var ruleKey = ""
    private var watch: UsageWatch? = null
    private var lastSave = 0L
    private var announced = emptySet<String>()

    /** The app whose internet is cut right now: on a break and on screen. Null most of the time. */
    @Volatile
    var cut: String? = null
        private set

    /** Apps on a break now, with when each break ends (ms since 1970). For the home screen. */
    @Volatile
    var endsAt: Map<String, Long> = emptyMap()
        private set

    /** Why breaks are not running, or null when they are. For the report. */
    fun problem(context: Context): String? {
        val policy = PolicyStore.get(context)
        return when {
            !policy.breaks.enabled -> "Off by policy"
            !UsageWatch.hasAccess(context) ->
                "Off: Keeper needs usage access, given once from the PC: adb shell appops set ${context.packageName} GET_USAGE_STATS allow"
            else -> null
        }
    }

    /** One tick. Returns true when the app to cut changed, so the firewall must be rebuilt. */
    @Synchronized
    fun tick(context: Context): Boolean {
        val ctx = context.applicationContext
        val policy = PolicyStore.get(ctx)
        if (!KeeperState(ctx).locked || problem(ctx) != null) return setCut(ctx, null, emptyMap())
        val rule = ruleFor(ctx)
        val front = (watch ?: UsageWatch(ctx).also { watch = it }).front()
        val now = SystemClock.elapsedRealtime()
        val newCut = rule.tick(now, front, Calls.active(ctx), FirewallConfig.loadBreakApps(ctx))
        val wallOffset = System.currentTimeMillis() - now
        val breaks = rule.onBreak().mapValues { it.value + wallOffset }
        if (now - lastSave >= SAVE_EVERY || breaks.keys != endsAt.keys) save(ctx, rule, now)
        return setCut(ctx, newCut, breaks).also { announce(ctx, breaks, policy.breaks.breakMinutes) }
    }

    /** A phone restart ends every break: the boot pass forgets the saved clocks. */
    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_STATE).commit()
        rule = null
    }

    private fun setCut(ctx: Context, newCut: String?, breaks: Map<String, Long>): Boolean {
        endsAt = breaks
        if (breaks.isEmpty() && announced.isNotEmpty()) announce(ctx, breaks, 0)
        if (newCut == cut) return false
        cut = newCut
        return true
    }

    /** The rule with the policy's numbers, with saved clocks put back. */
    private fun ruleFor(ctx: Context): BreakRule {
        val b = PolicyStore.get(ctx).breaks
        val key = "${b.useMinutes}/${b.breakMinutes}/${b.resetAfterMinutes}"
        rule?.takeIf { ruleKey == key }?.let { return it }
        val made = BreakRule(b.useMinutes * 60_000L, b.breakMinutes * 60_000L, b.resetAfterMinutes * 60_000L)
        load(ctx)?.let { made.restore(it) }
        rule = made
        ruleKey = key
        return made
    }

    private fun save(ctx: Context, rule: BreakRule, now: Long) {
        lastSave = now
        val clocks = JSONObject()
        rule.snapshot().forEach { (pkg, c) -> clocks.put(pkg, JSONArray().put(c.usedMs).put(c.lastSeen).put(c.breakUntil)) }
        val json = JSONObject().put("savedAt", now).put("clocks", clocks)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATE, json.toString()).apply()
    }

    /** Saved clocks from this boot; null after a restart (the clock they use started over). */
    private fun load(ctx: Context): Map<String, BreakRule.Clock>? = runCatching {
        val json = JSONObject(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATE, null) ?: return null)
        if (json.getLong("savedAt") > SystemClock.elapsedRealtime()) return null
        val clocks = json.getJSONObject("clocks")
        clocks.keys().asSequence().associateWith { pkg ->
            val a = clocks.getJSONArray(pkg)
            BreakRule.Clock(usedMs = a.getLong(0), lastSeen = a.getLong(1), breakUntil = a.getLong(2))
        }
    }.getOrNull()

    /**
     * A quiet notification for each break while it lasts, and a short message on screen when one
     * starts. Nothing to tap: the notification only says when the internet comes back.
     */
    private fun announce(ctx: Context, breaks: Map<String, Long>, breakMinutes: Int) {
        if (breaks.keys == announced) return
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
        val started = breaks.keys - announced
        val ended = announced - breaks.keys
        announced = breaks.keys
        ended.forEach { manager.cancel(it, NOTIFICATION_ID) }
        if (started.isEmpty()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Internet breaks", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows which app is on an internet break and when it ends."
                setShowBadge(false)
            },
        )
        val canPost = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        for (pkg in started) {
            val label = label(ctx, pkg)
            val until = breaks.getValue(pkg)
            if (canPost) {
                val notification = Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_keeper)
                    .setContentTitle("Internet break: $label")
                    .setContentText("Back at ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(until))}. Calls and messages still come through.")
                    .setOnlyAlertOnce(true)
                    .setTimeoutAfter((until - System.currentTimeMillis()).coerceAtLeast(1_000L))
                    .build()
                runCatching { manager.notify(pkg, NOTIFICATION_ID, notification) }
            }
            main.post { Toast.makeText(ctx, "$label: $breakMinutes-minute internet break", Toast.LENGTH_LONG).show() }
        }
    }

    private fun label(ctx: Context, pkg: String): String = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))).toString()
    }.getOrDefault(pkg)

    private const val NOTIFICATION_ID = 7
}

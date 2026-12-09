package com.odysseus.breaks

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.odysseus.R
import com.odysseus.firewall.FirewallConfig
import com.odysseus.policy.PolicyStore
import com.odysseus.state.OdysseusState
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Internet breaks on the phone: runs [BreakRule] on what is on screen, and says which apps the
 * firewall must cut off right now. The firewall service calls [tick] every few seconds while the
 * screen is on. The clocks are saved, so an Odysseus restart does not reset them; a phone restart does.
 *
 * Breaks need usage access, which can be switched off in Settings. Without it Odysseus cannot see
 * what is on screen, so it fails closed: every app that gets breaks stays offline (except during a
 * call) until usage access is back, and a notification says how to give it back.
 */
object Breaks {
    private const val PREFS = "odysseus_breaks"
    private const val KEY_STATE = "state"
    private const val CHANNEL = "breaks"
    private const val SAVE_EVERY = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var rule: BreakRule? = null
    private var ruleKey = ""
    private var watch: UsageWatch? = null
    private var lastSave = 0L
    private var announced = emptySet<String>()

    /**
     * The apps whose internet is cut right now: the app on a break while it is on screen, or every
     * app that gets breaks while usage access is off. Empty most of the time.
     */
    @Volatile
    var cut: Set<String> = emptySet()
        private set

    /** Apps on a break now, with when each break ends (ms since 1970). For the home screen. */
    @Volatile
    var endsAt: Map<String, Long> = emptyMap()
        private set

    /** What is wrong with breaks, or null when they run (or are off by policy). For the report and the home screen. */
    fun problem(context: Context): String? {
        val policy = PolicyStore.get(context)
        return when {
            !policy.breaks.enabled -> null
            !UsageWatch.hasAccess(context) ->
                "Odysseus has no usage access, so every app that gets breaks has no internet until it is back. " +
                    "Give it in Settings (Usage data access, Odysseus) or from the PC: adb shell appops set ${context.packageName} GET_USAGE_STATS allow"
            else -> null
        }
    }

    /** One tick. Returns true when the apps to cut changed, so the firewall must be rebuilt. */
    @Synchronized
    fun tick(context: Context): Boolean {
        val ctx = context.applicationContext
        val policy = PolicyStore.get(ctx)
        val apps = FirewallConfig.loadBreakApps(ctx)
        if (!OdysseusState(ctx).locked || !policy.breaks.enabled || apps.isEmpty()) {
            noticeNoAccess(ctx, false)
            return setCut(ctx, emptySet(), emptyMap())
        }
        if (!UsageWatch.hasAccess(ctx)) {
            // Fail closed. A call is never cut, even now.
            noticeNoAccess(ctx, true)
            return setCut(ctx, if (Calls.active(ctx)) emptySet() else apps, emptyMap())
        }
        noticeNoAccess(ctx, false)
        val rule = ruleFor(ctx)
        val front = (watch ?: UsageWatch(ctx).also { watch = it }).front()
        val now = SystemClock.elapsedRealtime()
        val newCut = rule.tick(now, front, Calls.active(ctx), apps)
        val wallOffset = System.currentTimeMillis() - now
        val breaks = rule.onBreak().mapValues { it.value + wallOffset }
        if (now - lastSave >= SAVE_EVERY || breaks.keys != endsAt.keys) save(ctx, rule, now)
        return setCut(ctx, setOfNotNull(newCut), breaks).also { announce(ctx, breaks, policy.breaks.breakMinutes) }
    }

    /** A phone restart ends every break: the boot pass forgets the saved clocks. */
    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_STATE).commit()
        rule = null
    }

    private fun setCut(ctx: Context, newCut: Set<String>, breaks: Map<String, Long>): Boolean {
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
        manager.createNotificationChannel(channel())
        val canPost = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        for (pkg in started) {
            val label = label(ctx, pkg)
            val until = breaks.getValue(pkg)
            if (canPost) {
                val notification = Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_odysseus)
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

    /**
     * While usage access is off: one notification that stays, saying why apps have no internet;
     * tapping it opens the usage access page.
     */
    private fun noticeNoAccess(ctx: Context, show: Boolean) {
        if (show == noAccessShown) return
        noAccessShown = show
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (!show) return manager.cancel(NO_ACCESS_ID)
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(channel())
        val open = PendingIntent.getActivity(
            ctx, NO_ACCESS_ID,
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_odysseus)
            .setContentTitle("Apps with breaks have no internet")
            .setContentText("Odysseus lost usage access. Tap, then switch Odysseus on.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        runCatching { manager.notify(NO_ACCESS_ID, notification) }
    }

    private fun channel() =
        NotificationChannel(CHANNEL, "Internet breaks", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows which app is on an internet break and when it ends."
            setShowBadge(false)
        }

    private fun label(ctx: Context, pkg: String): String = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))).toString()
    }.getOrDefault(pkg)

    private const val NOTIFICATION_ID = 7
    private const val NO_ACCESS_ID = 8

    /** Whether the no-access notification is up, so it is posted and cancelled only on a change. */
    @Volatile
    private var noAccessShown = false
}

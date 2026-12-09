package com.rajadi.lockdown.ui

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.breaks.Breaks
import com.rajadi.lockdown.breaks.UsageWatch
import com.rajadi.lockdown.enforce.Enforcer
import com.rajadi.lockdown.firewall.FirewallConfig
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.state.AdminPin
import com.rajadi.lockdown.state.KeeperState
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private enum class Mode { LOADING, NOT_OWNER, READY, LOCKED }

data class Tile(val label: String, val pkg: String, val icon: ImageBitmap?, val online: Boolean)

/** What the right side of a home row says: a break, or the minutes on screen today. */
private fun tileNote(pkg: String, minutes: Map<String, Int>, breaks: Map<String, Long>, timeFormat: java.text.DateFormat): String? {
    breaks[pkg]?.let { return "break till " + timeFormat.format(java.util.Date(it)) }
    val m = minutes[pkg] ?: return null
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

data class ReviewRow(val label: String, val pkg: String?, val online: Boolean, val sharedWith: String?)

/**
 * Keeper's home screen. Three states:
 * not device owner yet (shows the PC command), ready to lock (shows what was found), locked (the home screen).
 */
class HomeActivity : ComponentActivity() {
    private var mode by mutableStateOf(Mode.LOADING)
    private var tiles by mutableStateOf<List<Tile>>(emptyList())
    /** Minutes on screen today per app, and the apps on an internet break (until when). */
    private var minutes by mutableStateOf<Map<String, Int>>(emptyMap())
    private var breaks by mutableStateOf<Map<String, Long>>(emptyMap())
    private var review by mutableStateOf<List<ReviewRow>>(emptyList())
    private var working by mutableStateOf(false)
    /** The phone can only be locked once the Admin PIN exists. Checked again each time Home shows. */
    private var pinSet by mutableStateOf(false)
    /** Goes up each time Home comes to the front, so the screen starts at the top again. */
    private var shown by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keeperEdgeToEdge()
        setContent {
            KeeperTheme {
                // Home never goes "back" anywhere.
                BackHandler(enabled = mode == Mode.LOCKED) { }
                val grayscale = remember { PolicyStore.get(this).grayscaleIcons }
                when (mode) {
                    Mode.LOADING -> Box(Modifier.page())
                    Mode.NOT_OWNER -> NotOwnerScreen()
                    Mode.READY -> ReviewScreen(
                        review, working, pinSet,
                        onLock = ::lockPhone,
                        onCreatePin = {
                            startActivity(Intent(this, AdminActivity::class.java).putExtra(AdminActivity.EXTRA_CREATE_PIN, true))
                        },
                    )
                    Mode.LOCKED -> HomeScreen(
                        shown = shown,
                        tiles = tiles,
                        minutes = minutes,
                        breaks = breaks,
                        grayscale = grayscale,
                        onOpen = ::open,
                        onSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
                        onAdmin = { startActivity(Intent(this, AdminActivity::class.java)) },
                    )
                }
            }
        }
    }

    // Re-reads state when a pass or a removal finishes, even if it was started from adb or a broadcast.
    // Only then is the list of apps built again; pressing Home just shows the one already made.
    private val onKeeperChanged: () -> Unit = { refresh(rebuildTiles = true) }

    override fun onStart() {
        super.onStart()
        Keeper.addListener(onKeeperChanged)
    }

    override fun onStop() {
        Keeper.removeListener(onKeeperChanged)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        shown++
        refresh(rebuildTiles = false)
    }

    private fun refresh(rebuildTiles: Boolean) {
        val enforcer = Enforcer(this)
        val state = KeeperState(this)
        val policy = PolicyStore.get(this)
        mode = when {
            !enforcer.isDeviceOwner() -> Mode.NOT_OWNER
            !state.locked -> Mode.READY
            else -> Mode.LOCKED
        }
        // Not locked any more (removed from Admin or from adb): leave kiosk mode if still in it.
        if (mode != Mode.LOCKED) {
            val am = getSystemService(ActivityManager::class.java)
            if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) runCatching { stopLockTask() }
        }
        when (mode) {
            Mode.READY -> {
                pinSet = AdminPin.isSet(this)
                review = enforcer.resolve(policy).map { ReviewRow(it.rule.label, it.pkg, it.online, it.sharedWith) }
            }
            Mode.LOCKED -> {
                val ready = cachedTiles
                if (ready != null) tiles = ready
                // A pass that finished while Home was hidden (an app installed from Admin) may have
                // changed the list, so it is built again; plain Home presses reuse it.
                if (ready == null || rebuildTiles || state.lastApplyAt > tilesBuiltAt) buildTilesInBackground()
                refreshMinutesInBackground()
                startKioskIfAllowed()
                // A light safety net: re-check the whole phone at most every six hours, and at once
                // when an Admin maintenance window is past its time (in case its alarm was late).
                when {
                    state.hasLapsedWindow() -> Keeper.applyAsync(this, "maintenance window closed")
                    System.currentTimeMillis() - state.lastApplyAt > SIX_HOURS -> Keeper.applyAsync(this, "periodic check")
                }
            }
            else -> Unit
        }
    }

    private fun lockPhone() {
        // Without a PIN, whoever opened Admin first would make one and own the phone.
        if (!AdminPin.isSet(this)) {
            pinSet = false
            return
        }
        working = true
        KeeperState(this).locked = true
        Keeper.applyAsync(this, "first lock") {
            working = false
            refresh(rebuildTiles = true)
        }
    }

    /**
     * Looks the apps and their icons up off the main thread, then shows and keeps the result: the
     * built-in apps first, in policy order, then your apps from Play Store in name order.
     */
    private fun buildTilesInBackground() {
        val app = applicationContext
        tilesBuiltAt = System.currentTimeMillis()
        tileWorker.execute {
            val pm = app.packageManager
            fun icon(pkg: String) = runCatching { pm.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap() }.getOrNull()
            val builtIn = Enforcer(app).resolve(PolicyStore.get(app))
                // A role that shares its app with an earlier role (dialer and contacts in one app) gets no second tile.
                .filter { it.rule.showOnHome && it.pkg != null && it.sharedWith == null }
                .mapNotNull { resolved ->
                    val pkg = resolved.pkg ?: return@mapNotNull null
                    if (pm.getLaunchIntentForPackage(pkg) == null) return@mapNotNull null
                    Tile(resolved.rule.label, pkg, icon(pkg), resolved.online)
                }
            // Your apps, as the last pass found them.
            val yours = FirewallConfig.loadBreakApps(app)
                .filter { pm.getLaunchIntentForPackage(it) != null }
                .mapNotNull { pkg ->
                    val label = runCatching {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, android.content.pm.PackageManager.ApplicationInfoFlags.of(0))).toString()
                    }.getOrNull() ?: return@mapNotNull null
                    Tile(label, pkg, icon(pkg), online = true)
                }
                .sortedBy { it.label.lowercase() }
            val built = (builtIn + yours).distinctBy { it.pkg }
            cachedTiles = built
            runOnUiThread { tiles = built }
        }
    }

    /** Today's minutes per app (reading the day's usage takes a moment) and the current breaks. */
    private fun refreshMinutesInBackground() {
        val app = applicationContext
        breaks = Breaks.endsAt
        tileWorker.execute {
            val today = runCatching { UsageWatch.minutesToday(app) }.getOrDefault(emptyMap())
            runOnUiThread {
                minutes = today
                breaks = Breaks.endsAt
            }
        }
    }

    private fun startKioskIfAllowed() {
        if (!PolicyStore.get(this).lockTask) return
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val am = getSystemService(ActivityManager::class.java)
        if (dpm.isLockTaskPermitted(packageName) && am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
            runCatching { startLockTask() }
        }
    }

    private fun open(tile: Tile) {
        // The app is gone (uninstalled while Home was hidden): drop its tile instead of doing nothing.
        val intent = packageManager.getLaunchIntentForPackage(tile.pkg) ?: return buildTilesInBackground()
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private companion object {
        const val SIX_HOURS = 6 * 60 * 60 * 1000L

        /** The home screen's apps, kept while Keeper's process lives (it is the home screen, so: always). */
        @Volatile
        var cachedTiles: List<Tile>? = null

        /** When the list above was last started; a later pass means it may be out of date. */
        @Volatile
        var tilesBuiltAt = 0L
        val tileWorker: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "keeper-home") }
    }
}

@Composable
private fun HomeScreen(
    shown: Int,
    tiles: List<Tile>,
    minutes: Map<String, Int>,
    breaks: Map<String, Long>,
    grayscale: Boolean,
    onOpen: (Tile) -> Unit,
    onSettings: () -> Unit,
    onAdmin: () -> Unit,
) {
    val context = LocalContext.current
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    // The clock follows Android's minute tick and refreshes the moment the screen wakes,
    // so it never shows the time from before the phone slept.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                now = LocalDateTime.now()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        now = LocalDateTime.now()
        onDispose { context.unregisterReceiver(receiver) }
    }
    val timePattern = if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm"
    val noteTime = remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }
    val iconFilter = remember(grayscale) {
        if (grayscale) ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) else null
    }

    // Clock, apps and Settings scroll together when they do not fit (a large font, the phone
    // turned); otherwise Settings sits at the foot of the screen. Home always opens at the top.
    val scroll = rememberScrollState()
    LaunchedEffect(shown) { scroll.scrollTo(0) }
    FitOrScroll(
        scroll = scroll,
        top = {
            // Long-press the clock to open Admin.
            Column(
                Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures(onLongPress = { onAdmin() }) }
                    .padding(top = 24.dp, bottom = 32.dp),
            ) {
                Text(
                    now.format(DateTimeFormatter.ofPattern(timePattern)),
                    color = KeeperColors.ink,
                    fontSize = 64.sp,
                    fontWeight = FontWeight.Light,
                    maxLines = 1,
                )
                Text(
                    now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM")),
                    color = KeeperColors.dim,
                    fontSize = 16.sp,
                )
            }
            if (tiles.isEmpty()) Text("Loading...", color = KeeperColors.dim, fontSize = 16.sp)
            tiles.forEach { tile ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(tile) }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (tile.icon != null) {
                        Image(tile.icon, contentDescription = null, colorFilter = iconFilter, modifier = Modifier.size(28.dp))
                    } else {
                        Spacer(Modifier.size(28.dp))
                    }
                    Spacer(Modifier.size(18.dp))
                    Text(tile.label, color = KeeperColors.ink, fontSize = 22.sp, modifier = Modifier.weight(1f))
                    tileNote(tile.pkg, minutes, breaks, noteTime)?.let { note ->
                        Text(
                            note,
                            color = if (tile.pkg in breaks) KeeperColors.warn else KeeperColors.dim,
                            fontSize = 13.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        },
        bottom = {
            HorizontalDivider(color = KeeperColors.line)
            Text(
                "Settings",
                color = KeeperColors.dim,
                fontSize = 18.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onSettings)
                    .padding(vertical = 16.dp),
            )
        },
    )
}

@Composable
private fun ReviewScreen(rows: List<ReviewRow>, working: Boolean, pinSet: Boolean, onLock: () -> Unit, onCreatePin: () -> Unit) {
    val context = LocalContext.current
    FitOrScroll(top = {
        Text("Ready to lock", color = KeeperColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        val playStore = remember { PolicyStore.get(context).userApps.playStore }
        Text(
            if (playStore) {
                "Keeper is in charge of this phone. These built-in apps stay, and so does anything you install from Play Store. Everything else that came with the phone gets hidden."
            } else {
                "Keeper is in charge of this phone. These apps will stay. Everything else gets hidden, and only the apps marked online can reach the internet."
            },
            color = KeeperColors.dim,
            fontSize = 15.sp,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (playStore) {
                "Play Store stays open. Social media, short video, games and every browser but Brave are removed the moment they install. Apps you use for a long stretch get short internet breaks."
            } else {
                "Install anything you still need first. After locking, installs are blocked until you allow them in Admin."
            },
            color = KeeperColors.warn,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.label + if (row.online) "  (online)" else "", color = KeeperColors.ink, fontSize = 17.sp)
                        Text(
                            when {
                                row.pkg == null -> "Not installed"
                                row.sharedWith != null -> "${row.pkg} (same app as ${row.sharedWith})"
                                else -> row.pkg
                            },
                            color = if (row.pkg == null) KeeperColors.warn else KeeperColors.dim,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(if (row.pkg == null) "Missing" else "Found", color = if (row.pkg == null) KeeperColors.warn else KeeperColors.accent, fontSize = 14.sp)
                }
                HorizontalDivider(color = KeeperColors.line)
            }
        }
    }, bottom = {
        Spacer(Modifier.height(16.dp))
        if (!pinSet) {
            // The PIN comes first: a locked phone without one would let anyone make it and take over Admin.
            Text(
                "Create the Admin PIN first. Locking needs it, so nobody else can open Admin.",
                color = KeeperColors.warn,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onCreatePin,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(10.dp),
            ) { Text("Create the Admin PIN", fontSize = 17.sp) }
            Spacer(Modifier.height(8.dp))
        }
        Button(onClick = onLock, enabled = !working && pinSet, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(10.dp)) {
            Text(if (working) "Locking..." else "Lock this phone", fontSize = 17.sp)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "While debug mode is on, long-press the clock on the home screen to open Admin and remove the lockdown.",
            color = KeeperColors.dim,
            fontSize = 13.sp,
        )
    })
}

@Composable
private fun NotOwnerScreen() {
    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Keeper is installed", color = KeeperColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "It is not in charge of the phone yet. Nothing is locked. To hand it control, connect the phone to your PC with USB debugging on and run:",
            color = KeeperColors.dim,
            fontSize = 15.sp,
        )
        SelectionContainer {
            Text(
                "adb shell dpm set-device-owner com.rajadi.lockdown/.admin.KeeperAdminReceiver",
                color = KeeperColors.ink,
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(KeeperColors.panel, RoundedCornerShape(8.dp))
                    .padding(14.dp),
            )
        }
        Text(
            "The command only works when the phone has no accounts signed in (Google, Samsung) and no Secure Folder. You can sign back in afterwards. Then open Keeper again.",
            color = KeeperColors.dim,
            fontSize = 14.sp,
        )
        Text(
            "On Android 16 the command is refused once setup is finished, even with no accounts. The README has the extra lines that mark setup unfinished for a moment.",
            color = KeeperColors.warn,
            fontSize = 14.sp,
        )
    }
}

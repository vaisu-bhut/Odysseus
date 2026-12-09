package com.odysseus.ui

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import com.odysseus.Odysseus
import com.odysseus.breaks.Breaks
import com.odysseus.breaks.UsageWatch
import com.odysseus.enforce.Enforcer
import com.odysseus.policy.PolicyStore
import com.odysseus.state.OdysseusState
import com.odysseus.state.ResetPin
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private enum class Mode { LOADING, NOT_OWNER, READY, LOCKED }

data class Tile(val label: String, val component: ComponentName, val icon: ImageBitmap?) {
    val pkg: String get() = component.packageName
}

/** What the right side of a home row says: a break, or the minutes on screen today. */
private fun tileNote(pkg: String, minutes: Map<String, Int>, breaks: Map<String, Long>, timeFormat: java.text.DateFormat): String? {
    breaks[pkg]?.let { return "break till " + timeFormat.format(java.util.Date(it)) }
    val m = minutes[pkg] ?: return null
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

/**
 * Odysseus's home screen. Three states: not device owner yet (shows the PC command), ready to lock
 * (setup: the reset PIN, usage access, then Lock this phone), locked (every app on the phone).
 */
class HomeActivity : ComponentActivity() {
    private var mode by mutableStateOf(Mode.LOADING)
    private var tiles by mutableStateOf<List<Tile>>(emptyList())

    /** Minutes on screen today per app, and the apps on an internet break (until when). */
    private var minutes by mutableStateOf<Map<String, Int>>(emptyMap())
    private var breaks by mutableStateOf<Map<String, Long>>(emptyMap())

    /** Why breaks are not running (no usage access), shown at the top of Home. */
    private var breaksProblem by mutableStateOf<String?>(null)

    /** Setup: what the first lock will hide or remove, and which steps are done. */
    private var preview by mutableStateOf<List<String>?>(null)
    private var pinSet by mutableStateOf(false)
    private var usageAccess by mutableStateOf(false)
    private var working by mutableStateOf(false)

    /** Goes up each time Home comes to the front, so the screen starts at the top again. */
    private var shown by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        odysseusEdgeToEdge()
        setContent {
            OdysseusTheme {
                // Home never goes "back" anywhere.
                BackHandler(enabled = mode == Mode.LOCKED) { }
                val grayscale = remember { PolicyStore.get(this).grayscaleIcons }
                when (mode) {
                    Mode.LOADING -> Box(Modifier.page())
                    Mode.NOT_OWNER -> NotOwnerScreen()
                    Mode.READY -> SetupScreen(
                        preview = preview,
                        pinSet = pinSet,
                        usageAccess = usageAccess,
                        needsUsageAccess = PolicyStore.get(this).breaks.enabled,
                        working = working,
                        onCreatePin = {
                            startActivity(Intent(this, ResetActivity::class.java).putExtra(ResetActivity.EXTRA_CREATE_PIN, true))
                        },
                        onLock = ::lockPhone,
                    )
                    Mode.LOCKED -> HomeScreen(
                        shown = shown,
                        tiles = tiles,
                        minutes = minutes,
                        breaks = breaks,
                        breaksProblem = breaksProblem,
                        grayscale = grayscale,
                        onOpen = ::open,
                        onReset = { startActivity(Intent(this, ResetActivity::class.java)) },
                    )
                }
            }
        }
    }

    // Re-reads state when a pass or a removal finishes, even if it was started from adb or a broadcast.
    // Only then is the list of apps built again; pressing Home just shows the one already made.
    private val onOdysseusChanged: () -> Unit = { refresh(rebuildTiles = true) }

    override fun onStart() {
        super.onStart()
        Odysseus.addListener(onOdysseusChanged)
    }

    override fun onStop() {
        Odysseus.removeListener(onOdysseusChanged)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        shown++
        refresh(rebuildTiles = false)
    }

    private fun refresh(rebuildTiles: Boolean) {
        val enforcer = Enforcer(this)
        val state = OdysseusState(this)
        mode = when {
            !enforcer.isDeviceOwner() -> Mode.NOT_OWNER
            !state.locked -> Mode.READY
            else -> Mode.LOCKED
        }
        when (mode) {
            Mode.READY -> {
                pinSet = ResetPin.isSet(this)
                usageAccess = UsageWatch.hasAccess(this)
                if (preview == null || rebuildTiles) buildPreviewInBackground()
            }
            Mode.LOCKED -> {
                breaksProblem = Breaks.problem(this)
                val ready = cachedTiles
                if (ready != null) tiles = ready
                // A pass that finished while Home was hidden may have changed the list, so it is
                // built again; plain Home presses reuse it.
                if (ready == null || rebuildTiles || state.lastApplyAt > tilesBuiltAt) buildTilesInBackground()
                refreshMinutesInBackground()
                // A light safety net: re-check the whole phone at most every six hours, and at once
                // when the default Phone or Messages app changed (a Samsung app may hide or come back).
                when {
                    enforcer.defaultsKey() != state.lastDefaults -> Odysseus.applyAsync(this, "default apps changed")
                    System.currentTimeMillis() - state.lastApplyAt > SIX_HOURS -> Odysseus.applyAsync(this, "periodic check")
                }
            }
            else -> Unit
        }
    }

    private fun lockPhone() {
        // Without a PIN there would be no way out at all; without usage access every app with breaks would be offline.
        if (!ResetPin.isSet(this) || (PolicyStore.get(this).breaks.enabled && !UsageWatch.hasAccess(this))) {
            refresh(rebuildTiles = false)
            return
        }
        working = true
        OdysseusState(this).locked = true
        Odysseus.applyAsync(this, "first lock") {
            working = false
            refresh(rebuildTiles = true)
        }
    }

    private fun buildPreviewInBackground() {
        val app = applicationContext
        worker.execute {
            val names = runCatching { Enforcer(app).preview(PolicyStore.get(app)) }.getOrDefault(emptyList())
            runOnUiThread { preview = names }
        }
    }

    /** Looks the apps and their icons up off the main thread, then shows and keeps the result, in name order. */
    private fun buildTilesInBackground() {
        val app = applicationContext
        tilesBuiltAt = System.currentTimeMillis()
        worker.execute {
            val pm = app.packageManager
            val built = pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                PackageManager.ResolveInfoFlags.of(0),
            )
                .filter { it.activityInfo.packageName != app.packageName }
                .map { info ->
                    Tile(
                        label = info.loadLabel(pm).toString(),
                        component = ComponentName(info.activityInfo.packageName, info.activityInfo.name),
                        icon = runCatching { info.loadIcon(pm).toBitmap(96, 96).asImageBitmap() }.getOrNull(),
                    )
                }
                .distinctBy { it.component }
                .sortedBy { it.label.lowercase() }
            cachedTiles = built
            runOnUiThread { tiles = built }
        }
    }

    /** Today's minutes per app (reading the day's usage takes a moment) and the current breaks. */
    private fun refreshMinutesInBackground() {
        val app = applicationContext
        breaks = Breaks.endsAt
        worker.execute {
            val today = runCatching { UsageWatch.minutesToday(app) }.getOrDefault(emptyMap())
            runOnUiThread {
                minutes = today
                breaks = Breaks.endsAt
            }
        }
    }

    private fun open(tile: Tile) {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(tile.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        // The app is gone (uninstalled while Home was hidden): drop its tile instead of doing nothing.
        if (runCatching { startActivity(intent) }.isFailure) buildTilesInBackground()
    }

    private companion object {
        const val SIX_HOURS = 6 * 60 * 60 * 1000L

        /** The home screen's apps, kept while Odysseus's process lives (it is the home screen, so: always). */
        @Volatile
        var cachedTiles: List<Tile>? = null

        /** When the list above was last started; a later pass means it may be out of date. */
        @Volatile
        var tilesBuiltAt = 0L
        val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "odysseus-home") }
    }
}

@Composable
private fun HomeScreen(
    shown: Int,
    tiles: List<Tile>,
    minutes: Map<String, Int>,
    breaks: Map<String, Long>,
    breaksProblem: String?,
    grayscale: Boolean,
    onOpen: (Tile) -> Unit,
    onReset: () -> Unit,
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

    // Home always opens at the top.
    val scroll = rememberScrollState()
    LaunchedEffect(shown) { scroll.scrollTo(0) }
    Column(Modifier.page().verticalScroll(scroll)) {
        // Long-press the clock for the reset PIN.
        Column(
            Modifier
                .fillMaxWidth()
                .pointerInput(Unit) { detectTapGestures(onLongPress = { onReset() }) }
                .padding(top = 24.dp, bottom = 32.dp),
        ) {
            Text(
                now.format(DateTimeFormatter.ofPattern(timePattern)),
                color = OdysseusColors.ink,
                fontSize = 64.sp,
                fontWeight = FontWeight.Light,
                maxLines = 1,
            )
            Text(
                now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM")),
                color = OdysseusColors.dim,
                fontSize = 16.sp,
            )
        }
        if (breaksProblem != null) {
            Text(breaksProblem, color = OdysseusColors.warn, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            UsageAccessButton()
            Spacer(Modifier.height(16.dp))
        }
        if (tiles.isEmpty()) Text("Loading...", color = OdysseusColors.dim, fontSize = 16.sp)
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
                Text(tile.label, color = OdysseusColors.ink, fontSize = 22.sp, modifier = Modifier.weight(1f))
                tileNote(tile.pkg, minutes, breaks, noteTime)?.let { note ->
                    Text(
                        note,
                        color = if (tile.pkg in breaks) OdysseusColors.warn else OdysseusColors.dim,
                        fontSize = 13.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupScreen(
    preview: List<String>?,
    pinSet: Boolean,
    usageAccess: Boolean,
    needsUsageAccess: Boolean,
    working: Boolean,
    onCreatePin: () -> Unit,
    onLock: () -> Unit,
) {
    val accessDone = usageAccess || !needsUsageAccess
    FitOrScroll(top = {
        Text("Ready to lock", color = OdysseusColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        listOf(
            "Odysseus takes charge of this phone. It cannot be uninstalled, and the only way out is the reset PIN, which erases the phone.",
            "Samsung's own apps are hidden. Camera stays, and so do Phone, Messages, Contacts, Clock, Calendar and My Files until Google's take over.",
            "Social media, short video, streaming, dating apps, games and every browser but Brave are removed the moment they install. Everything else in Play Store installs as normal, and you can uninstall any app.",
            "After 25 minutes in one app, it gets a 5-minute internet break. Never during a call.",
        ).forEach { line ->
            Text(line, color = OdysseusColors.dim, fontSize = 15.sp, modifier = Modifier.padding(vertical = 4.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text("Hidden or removed when you lock", color = OdysseusColors.ink, fontSize = 17.sp)
        Text(
            when {
                preview == null -> "Looking..."
                preview.isEmpty() -> "Nothing on this phone."
                else -> preview.joinToString()
            },
            color = OdysseusColors.dim,
            fontSize = 14.sp,
        )
        Text(
            "Hidden apps keep their data until the phone is reset, but cannot be opened. Save anything you need from them first.",
            color = OdysseusColors.warn,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }, bottom = {
        Spacer(Modifier.height(16.dp))
        SetupStep("1. Create the reset PIN", done = pinSet) {
            OutlinedButton(
                onClick = onCreatePin,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
            ) { Text("Create the reset PIN") }
        }
        if (needsUsageAccess) {
            SetupStep("2. Give usage access, for internet breaks", done = usageAccess) { UsageAccessButton() }
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = onLock,
            enabled = !working && pinSet && accessDone,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (working) "Locking..." else "Lock this phone", fontSize = 17.sp) }
    })
}

@Composable
private fun SetupStep(title: String, done: Boolean, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = OdysseusColors.ink, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Text(if (done) "Done" else "To do", color = if (done) OdysseusColors.accent else OdysseusColors.warn, fontSize = 14.sp)
    }
    if (!done) action()
}

@Composable
private fun NotOwnerScreen() {
    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Odysseus is installed", color = OdysseusColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "It is not in charge of the phone yet. Nothing is locked. To hand it control, connect the phone to your PC with USB debugging on and run:",
            color = OdysseusColors.dim,
            fontSize = 15.sp,
        )
        SelectionContainer {
            Text(
                "adb shell dpm set-device-owner com.odysseus/.admin.OdysseusAdminReceiver",
                color = OdysseusColors.ink,
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(OdysseusColors.panel, RoundedCornerShape(8.dp))
                    .padding(14.dp),
            )
        }
        Text(
            "The command only works when the phone has no accounts signed in (Google, Samsung) and no Secure Folder. You can sign back in afterwards. Then open Odysseus again.",
            color = OdysseusColors.dim,
            fontSize = 14.sp,
        )
        Text(
            "On Android 16 the command is refused once setup is finished, even with no accounts. The README has the extra lines that mark setup unfinished for a moment.",
            color = OdysseusColors.warn,
            fontSize = 14.sp,
        )
    }
}

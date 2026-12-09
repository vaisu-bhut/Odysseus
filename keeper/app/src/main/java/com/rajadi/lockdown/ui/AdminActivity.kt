package com.rajadi.lockdown.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.breaks.UsageWatch
import com.rajadi.lockdown.enforce.Enforcer
import com.rajadi.lockdown.enforce.Report
import com.rajadi.lockdown.enforce.ReportLine
import com.rajadi.lockdown.enforce.Status
import com.rajadi.lockdown.policy.BluetoothMode
import com.rajadi.lockdown.policy.Policy
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.policy.WifiMode
import com.rajadi.lockdown.state.AdminPin
import com.rajadi.lockdown.state.KeeperState
import com.rajadi.lockdown.state.Window
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** PIN-protected admin: what Keeper applied, switches for setup work, and (debug only) removal. */
class AdminActivity : ComponentActivity() {
    private var unlocked by mutableStateOf(false)
    private var report by mutableStateOf<Report?>(null)
    private var working by mutableStateOf(false)
    private var removed by mutableStateOf(false)
    private var stateVersion by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keeperEdgeToEdge()
        // Turning the phone rebuilds the screen; it stays unlocked. Leaving Admin still locks it
        // (onStop clears this before it is saved), so a reopened or restarted Admin asks again.
        unlocked = savedInstanceState?.getBoolean(KEY_UNLOCKED) == true
        report = KeeperState(this).lastReport()
        // Opened from "Create the Admin PIN" before locking: back to the review screen once it is made.
        val justCreatePin = intent.getBooleanExtra(EXTRA_CREATE_PIN, false)
        setContent {
            KeeperTheme {
                if (!unlocked) {
                    PinGate(onUnlocked = { if (justCreatePin) finish() else unlocked = true })
                } else {
                    AdminScreen()
                }
            }
        }
    }

    // A pass finished elsewhere (a window closed by its alarm, a Bluetooth event): show it.
    // After a removal the saved state is cleared; keep showing what the removal did.
    private val onKeeperChanged: () -> Unit = {
        KeeperState(this).lastReport()?.let { report = it }
        stateVersion++
    }

    override fun onStart() {
        super.onStart()
        Keeper.addListener(onKeeperChanged)
    }

    override fun onStop() {
        Keeper.removeListener(onKeeperChanged)
        super.onStop()
        // Leaving Admin locks it again.
        if (!isChangingConfigurations) unlocked = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_UNLOCKED, unlocked && isChangingConfigurations)
    }

    companion object {
        private const val KEY_UNLOCKED = "unlocked"

        /** Set by the review screen: Admin only creates the PIN, then closes. */
        const val EXTRA_CREATE_PIN = "com.rajadi.lockdown.extra.CREATE_PIN"
    }

    @Composable
    private fun AdminScreen() {
        val state = remember(stateVersion) { KeeperState(this) }
        val policy = remember { PolicyStore.get(this) }
        val owner = remember(stateVersion, removed) { Enforcer(this).isDeviceOwner() }
        // An offline-first map app (CoMaps) downloads maps by itself, so it needs no Maps switch.
        val mapsSwitch = remember(stateVersion) {
            Enforcer(this).resolve(policy).firstOrNull { it.rule.role == "maps" }?.let { it.pkg != null && !it.online } ?: false
        }
        var confirmRemove by rememberSaveable { mutableStateOf(false) }

        LazyColumn(Modifier.page(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Text("Admin", color = KeeperColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})  ·  ${Build.MANUFACTURER} ${Build.MODEL}",
                    color = KeeperColors.dim,
                    fontSize = 13.sp,
                )
                Text(
                    (if (owner) "Device owner" else "Not device owner") + if (policy.debugMode) "  ·  Debug mode" else "",
                    color = if (owner) KeeperColors.accent else KeeperColors.warn,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(16.dp))
            }

            if (removed) {
                item {
                    Text(
                        "Lockdown removed. Keeper is a normal app again and can be uninstalled.",
                        color = KeeperColors.accent,
                        fontSize = 16.sp,
                    )
                }
            } else {
                item {
                    Text(
                        "Each switch opens one thing for a short time and closes by itself.",
                        color = KeeperColors.dim,
                        fontSize = 13.sp,
                    )
                    if (policy.userApps.playStore) {
                        WindowToggle(state, policy, Window.INSTALLS, "Allow installs from the PC", "Play Store is always open. This is for adding or updating Notifications, Notes or Maps from the PC.")
                    } else {
                        WindowToggle(state, policy, Window.INSTALLS, "Allow app installs", "For adding or updating Notifications, Notes or Maps.")
                    }
                    if (mapsSwitch) {
                        WindowToggle(state, policy, Window.MAPS_ONLINE, "Let Maps go online", "So Maps can download or refresh offline areas.")
                    }
                    WindowToggle(state, policy, Window.SETUP_PROMPTS, "Allow permission prompts", "For permissions Android will not let Keeper grant itself.")
                    if (!policy.debugMode) {
                        WindowToggle(state, policy, Window.USB_DEBUGGING, "Allow USB debugging", "Lets your PC update Keeper over USB.")
                    }
                    if (!policy.usb.fileTransfer || !policy.usb.drives) {
                        WindowToggle(
                            state, policy, Window.USB_TRANSFER, "USB file transfer",
                            "Lets a PC copy music and photos over the cable. Connect it, tap the USB notification and pick File transfer.",
                        )
                    }
                    if (policy.radios.wifi == WifiMode.SAVED) {
                        WindowToggle(
                            state, policy, Window.JOIN_WIFI, "Join a Wi-Fi network",
                            "Opens Wi-Fi settings; a cafe or hotel sign-in page can open too. Apps stay firewalled.",
                        )
                    }
                    if (policy.radios.bluetooth == BluetoothMode.SAFE_LIST) {
                        WindowToggle(
                            state, policy, Window.PAIR_BLUETOOTH, "Pair a Bluetooth device",
                            "Opens Bluetooth settings. What is paired when this closes becomes the safe list, so unpair anything you do not know.",
                        )
                    }
                    if (policy.debugMode && policy.radios.wifi == WifiMode.OFF) {
                        Toggle("Wi-Fi for testing", "Uses Wi-Fi networks saved before locking. Apps stay firewalled. For phones without working mobile data.", state.allowWifi, enabled = !working) {
                            state.allowWifi = it
                            reapply("wifi for testing: $it")
                        }
                    }
                    if (policy.breaks.enabled && !UsageWatch.hasAccess(this@AdminActivity)) {
                        // Internet breaks need usage access. The PC command in the README gives it too.
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Internet breaks are off: Keeper needs usage access. Turn on Keeper in the list that opens, then come back.",
                            color = KeeperColors.warn,
                            fontSize = 14.sp,
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    startActivity(
                                        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName")),
                                    )
                                }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("Open usage access") }
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { reapply("applied from Admin") },
                        enabled = !working,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text(if (working) "Applying..." else "Apply policy now") }

                    if (policy.debugMode && owner) {
                        Spacer(Modifier.height(8.dp))
                        if (!confirmRemove) {
                            OutlinedButton(
                                onClick = { confirmRemove = true },
                                enabled = !working,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("Remove lockdown", color = KeeperColors.fail) }
                        } else {
                            Text(
                                "This shows every app again, turns the firewall off and makes Keeper a normal app. Nothing on the phone is deleted.",
                                color = KeeperColors.warn,
                                fontSize = 14.sp,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { confirmRemove = false }, modifier = Modifier.weight(1f)) { Text("Cancel") }
                                Button(
                                    onClick = { remove() },
                                    enabled = !working,
                                    colors = ButtonDefaults.buttonColors(containerColor = KeeperColors.fail),
                                    modifier = Modifier.weight(1f),
                                ) { Text("Remove") }
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                }
                if (policy.radios.bluetooth == BluetoothMode.SAFE_LIST) {
                    item { BluetoothSection(state) }
                }
            }

            val current = report
            item {
                Text("Last pass", color = KeeperColors.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (current == null) {
                    Text("Nothing applied yet.", color = KeeperColors.dim, fontSize = 14.sp)
                } else {
                    val stamp = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(current.createdAt))
                    Text(
                        "$stamp  ·  ${current.failures} failed, ${current.warnings} warnings  ·  ${KeeperState(this@AdminActivity).lastReason}",
                        color = KeeperColors.dim,
                        fontSize = 13.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (current != null) {
                // Failures first, then warnings, then everything else.
                val sorted = current.lines.sortedBy {
                    when (it.status) {
                        Status.FAIL -> 0
                        Status.WARN -> 1
                        Status.OK -> 2
                    }
                }
                items(sorted) { line -> ReportRow(line) }
            }
        }
    }

    /** A maintenance-window switch: shows until when it is open, and opens the Settings page it is for. */
    @Composable
    private fun WindowToggle(state: KeeperState, policy: Policy, window: Window, title: String, detail: String) {
        val until = state.openUntil(window)
        val minutes = policy.maintenance.minutesFor(window.key, window.defaultMinutes)
        Toggle(
            title,
            if (until > 0) "On until ${timeText(until)}. $detail" else "$detail Closes by itself after $minutes min.",
            until > 0,
            enabled = !working,
        ) { on ->
            if (on) {
                state.open(window, minutes)
                // Pairing needs Bluetooth on, even if it was switched off because of an unknown device.
                if (window == Window.PAIR_BLUETOOTH) state.bluetoothBlocked = ""
            } else {
                state.close(window)
            }
            reapply("${window.key}: " + if (on) "open for $minutes min" else "closed") {
                // Only if Admin is still on screen and the window is still open when the pass ends.
                val shown = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (on && shown && KeeperState(this).openUntil(window) > 0) openSettingsFor(window)
            }
        }
    }

    @Composable
    private fun BluetoothSection(state: KeeperState) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Bluetooth safe list", color = KeeperColors.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            val safe = state.safeDevices
            when {
                safe == null -> Text("Made when Bluetooth first comes on, from the devices paired then.", color = KeeperColors.dim, fontSize = 14.sp)
                safe.isEmpty() -> Text("No devices yet. Use Pair a Bluetooth device.", color = KeeperColors.dim, fontSize = 14.sp)
                else -> safe.forEach { Text("${it.name}  ·  ${it.address}", color = KeeperColors.ink, fontSize = 15.sp) }
            }
            if (state.bluetoothBlocked.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("Bluetooth is off: ${state.bluetoothBlocked}.", color = KeeperColors.warn, fontSize = 14.sp)
                Text(
                    "If you do not know that device, open Pair a Bluetooth device and unpair it there instead.",
                    color = KeeperColors.dim,
                    fontSize = 13.sp,
                )
                OutlinedButton(
                    onClick = {
                        state.bluetoothBlocked = ""
                        reapply("Bluetooth turned back on from Admin")
                    },
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) { Text("Turn Bluetooth back on") }
            }
            Spacer(Modifier.height(20.dp))
        }
    }

    private fun openSettingsFor(window: Window) {
        val action = when (window) {
            Window.JOIN_WIFI -> Settings.ACTION_WIFI_SETTINGS
            Window.PAIR_BLUETOOTH -> Settings.ACTION_BLUETOOTH_SETTINGS
            // Only when Android did not switch debugging on by itself.
            Window.USB_DEBUGGING ->
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS.takeIf {
                    Settings.Global.getInt(contentResolver, Settings.Global.ADB_ENABLED, 0) == 0
                }
            else -> null
        } ?: return
        // In its own task: when the window closes and Settings leaves the kiosk list, Android ends
        // that whole task. Opened inside Keeper's task, the page could stay on screen.
        runCatching { startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun timeText(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

    private fun reapply(reason: String, then: (() -> Unit)? = null) {
        working = true
        stateVersion++
        Keeper.applyAsync(this, reason) {
            report = it
            working = false
            stateVersion++
            then?.invoke()
        }
    }

    private fun remove() {
        working = true
        runCatching { stopLockTask() }
        Keeper.removeAsync(this) {
            report = it
            working = false
            removed = true
        }
    }
}

@Composable
private fun Toggle(title: String, detail: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row is the switch, so the text can be tapped too. While a pass is running every
    // switch waits, so a quick on-off cannot leave a Settings page open behind it.
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = KeeperColors.ink, fontSize = 17.sp)
            Text(detail, color = KeeperColors.dim, fontSize = 13.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
    HorizontalDivider(color = KeeperColors.line)
}

@Composable
private fun ReportRow(line: ReportLine) {
    val color = when (line.status) {
        Status.OK -> KeeperColors.accent
        Status.WARN -> KeeperColors.warn
        Status.FAIL -> KeeperColors.fail
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            when (line.status) {
                Status.OK -> "OK  "
                Status.WARN -> "WARN"
                Status.FAIL -> "FAIL"
            },
            color = color,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(44.dp),
        )
        Column(Modifier.weight(1f)) {
            Text("${line.area}: ${line.item}", color = KeeperColors.ink, fontSize = 14.sp)
            if (line.detail.isNotBlank()) Text(line.detail, color = KeeperColors.dim, fontSize = 12.sp)
        }
    }
}

@Composable
private fun PinGate(onUnlocked: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val creating = remember { !AdminPin.isSet(context) }
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (checking) return
        // The PIN hash is deliberately slow, so it runs off the main thread.
        if (creating) {
            when {
                pin.length < AdminPin.MIN_LENGTH -> message = "Use at least ${AdminPin.MIN_LENGTH} digits."
                pin != confirm -> message = "The two PINs do not match."
                else -> {
                    checking = true
                    val chosen = pin
                    scope.launch {
                        withContext(Dispatchers.Default) { AdminPin.set(context, chosen) }
                        checking = false
                        onUnlocked()
                    }
                }
            }
        } else {
            val wait = AdminPin.lockedFor(context)
            if (wait > 0) {
                message = "Too many wrong tries. Try again in ${wait / 60000 + 1} min."
            } else {
                checking = true
                val entered = pin
                scope.launch {
                    val ok = withContext(Dispatchers.Default) { AdminPin.check(context, entered) }
                    checking = false
                    if (ok) {
                        onUnlocked()
                    } else {
                        pin = ""
                        message = "Wrong PIN."
                    }
                }
            }
        }
    }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (creating) "Create an Admin PIN" else "Admin PIN", color = KeeperColors.ink, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (creating) "At least ${AdminPin.MIN_LENGTH} digits. Give it to someone you trust if you want the lock to hold against yourself."
            else "Enter the PIN to change how the phone is locked.",
            color = KeeperColors.dim,
            fontSize = 15.sp,
        )
        // Enter on the keyboard moves to the next box, and from the last one unlocks.
        PinField("PIN", pin, last = !creating, onDone = ::submit) { pin = it }
        if (creating) PinField("Confirm PIN", confirm, last = true, onDone = ::submit) { confirm = it }
        if (message.isNotEmpty()) Text(message, color = KeeperColors.warn, fontSize = 14.sp)
        Button(
            onClick = ::submit,
            enabled = !checking,
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (checking) "Checking..." else if (creating) "Save PIN" else "Unlock") }
    }
}

@Composable
private fun PinField(label: String, value: String, last: Boolean, onDone: () -> Unit, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(12)) },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.NumberPassword,
            imeAction = if (last) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth(),
    )
}

package com.rajadi.lockdown.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.enforce.Enforcer
import com.rajadi.lockdown.enforce.Report
import com.rajadi.lockdown.enforce.ReportLine
import com.rajadi.lockdown.enforce.Status
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.state.AdminPin
import com.rajadi.lockdown.state.KeeperState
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
        report = KeeperState(this).lastReport()
        setContent {
            KeeperTheme {
                if (!unlocked) {
                    PinGate(onUnlocked = { unlocked = true })
                } else {
                    AdminScreen()
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Leaving Admin locks it again.
        if (!isChangingConfigurations) unlocked = false
    }

    @Composable
    private fun AdminScreen() {
        val state = remember(stateVersion) { KeeperState(this) }
        val policy = remember { PolicyStore.get(this) }
        val owner = remember(stateVersion, removed) { Enforcer(this).isDeviceOwner() }
        var confirmRemove by remember { mutableStateOf(false) }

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
                    Toggle("Allow app installs", "For adding the Notifications and Notes apps. Turn off when done.", state.allowInstalls) {
                        state.allowInstalls = it
                        reapply("allow installs: $it")
                    }
                    Toggle("Let Maps go online", "So Maps can download or refresh offline areas. Turn off when done.", state.mapsOnline) {
                        state.mapsOnline = it
                        reapply("maps online: $it")
                    }
                    Toggle("Allow permission prompts", "For permissions Android will not let Keeper grant itself. Turn off when done.", state.setupPrompts) {
                        state.setupPrompts = it
                        reapply("permission prompts: $it")
                    }
                    if (!policy.debugMode) {
                        Toggle("Allow USB debugging", "Lets your PC update Keeper over USB. Turn off when done.", state.allowDebugging) {
                            state.allowDebugging = it
                            reapply("usb debugging: $it")
                        }
                    }
                    if (policy.debugMode) {
                        Toggle("Wi-Fi for testing", "Uses Wi-Fi networks saved before locking. Apps stay firewalled. For phones without working mobile data.", state.allowWifi) {
                            state.allowWifi = it
                            reapply("wifi for testing: $it")
                        }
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
                // Problems first, then everything else.
                val sorted = current.lines.sortedBy { if (it.status == Status.OK) 1 else 0 }
                items(sorted) { line -> ReportRow(line) }
            }
        }
    }

    private fun reapply(reason: String) {
        working = true
        stateVersion++
        Keeper.applyAsync(this, reason) {
            report = it
            working = false
            stateVersion++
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
private fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = KeeperColors.ink, fontSize = 17.sp)
            Text(detail, color = KeeperColors.dim, fontSize = 13.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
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

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (creating) "Create an Admin PIN" else "Admin PIN", color = KeeperColors.ink, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (creating) "At least ${AdminPin.MIN_LENGTH} digits. Give it to someone you trust if you want the lock to hold against yourself."
            else "Enter the PIN to change how the phone is locked.",
            color = KeeperColors.dim,
            fontSize = 15.sp,
        )
        PinField("PIN", pin) { pin = it }
        if (creating) PinField("Confirm PIN", confirm) { confirm = it }
        if (message.isNotEmpty()) Text(message, color = KeeperColors.warn, fontSize = 14.sp)
        Button(
            onClick = {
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
            },
            enabled = !checking,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (checking) "Checking..." else if (creating) "Save PIN" else "Unlock") }
    }
}

@Composable
private fun PinField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(12)) },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = Modifier.fillMaxWidth(),
    )
}

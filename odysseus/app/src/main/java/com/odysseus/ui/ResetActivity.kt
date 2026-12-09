package com.odysseus.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.odysseus.Odysseus
import com.odysseus.breaks.Breaks
import com.odysseus.enforce.Enforcer
import com.odysseus.enforce.Report
import com.odysseus.enforce.ReportLine
import com.odysseus.enforce.Status
import com.odysseus.state.OdysseusState
import com.odysseus.state.ResetPin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * The reset PIN: the only way out of Odysseus. Before locking it creates the PIN. After locking,
 * the right PIN opens one action, erasing the phone, plus what the last pass did.
 */
class ResetActivity : ComponentActivity() {
    private var unlocked by mutableStateOf(false)
    private var report by mutableStateOf<Report?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        odysseusEdgeToEdge()
        // Turning the phone rebuilds the screen; it stays unlocked. Leaving still locks it (onStop
        // clears this before it is saved), so a reopened screen asks again.
        unlocked = savedInstanceState?.getBoolean(KEY_UNLOCKED) == true
        report = OdysseusState(this).lastReport()
        // Opened from "Create the reset PIN" before locking: back to setup once it is made.
        val justCreatePin = intent.getBooleanExtra(EXTRA_CREATE_PIN, false)
        setContent {
            OdysseusTheme {
                if (!unlocked) {
                    PinGate(onUnlocked = { if (justCreatePin) finish() else unlocked = true })
                } else {
                    ResetScreen()
                }
            }
        }
    }

    private val onOdysseusChanged: () -> Unit = { OdysseusState(this).lastReport()?.let { report = it } }

    override fun onStart() {
        super.onStart()
        Odysseus.addListener(onOdysseusChanged)
    }

    override fun onStop() {
        Odysseus.removeListener(onOdysseusChanged)
        super.onStop()
        if (!isChangingConfigurations) unlocked = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_UNLOCKED, unlocked && isChangingConfigurations)
    }

    companion object {
        private const val KEY_UNLOCKED = "unlocked"

        /** Set by the setup screen: this screen only creates the PIN, then closes. */
        const val EXTRA_CREATE_PIN = "com.odysseus.extra.CREATE_PIN"
    }

    @Composable
    private fun ResetScreen() {
        var confirm by rememberSaveable { mutableStateOf(false) }
        var erasing by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val breaksProblem = remember(report) { Breaks.problem(this) }

        LazyColumn(Modifier.page(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Text("Reset this phone", color = OdysseusColors.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                Text(
                    "This erases everything on the phone: apps, photos, messages, accounts, and Odysseus itself. " +
                        "The phone restarts like new, with the apps it came with.",
                    color = OdysseusColors.ink,
                    fontSize = 16.sp,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Back up anything you want to keep first (Google Photos, Google Drive). It cannot be undone.",
                    color = OdysseusColors.warn,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(16.dp))
                if (!confirm) {
                    Button(
                        onClick = { confirm = true },
                        colors = ButtonDefaults.buttonColors(containerColor = OdysseusColors.fail),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("Erase and reset", fontSize = 17.sp) }
                } else {
                    Text("Erase everything now?", color = OdysseusColors.ink, fontSize = 17.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { confirm = false },
                            enabled = !erasing,
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        ) { Text("Cancel") }
                        Button(
                            onClick = {
                                erasing = true
                                error = ""
                                scope.launch {
                                    // Only comes back if Android refused or could not restart; otherwise the phone restarts and erases.
                                    val failed = withContext(Dispatchers.Default) { Enforcer(this@ResetActivity).resetPhone() }
                                    erasing = false
                                    error = if (failed != null) {
                                        "Android did not erase the phone: $failed"
                                    } else {
                                        "Android took the request but did not restart to erase. Restart the phone and try again."
                                    }
                                    // Puts back the factory reset lock that resetPhone lifted.
                                    Odysseus.applyAsync(this@ResetActivity, "reset did not happen")
                                }
                            },
                            enabled = !erasing,
                            colors = ButtonDefaults.buttonColors(containerColor = OdysseusColors.fail),
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        ) { Text(if (erasing) "Erasing..." else "Erase now") }
                    }
                }
                if (error.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(error, color = OdysseusColors.fail, fontSize = 14.sp)
                }
                Spacer(Modifier.height(24.dp))
                if (breaksProblem != null) {
                    Text(breaksProblem, color = OdysseusColors.warn, fontSize = 14.sp)
                    UsageAccessButton()
                    Spacer(Modifier.height(20.dp))
                }
            }

            val current = report
            item {
                Text("Last pass", color = OdysseusColors.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (current == null) {
                    Text("Nothing applied yet.", color = OdysseusColors.dim, fontSize = 14.sp)
                } else {
                    val stamp = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(current.createdAt))
                    Text(
                        "$stamp  ·  ${current.failures} failed, ${current.warnings} warnings  ·  ${OdysseusState(this@ResetActivity).lastReason}",
                        color = OdysseusColors.dim,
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
}

/** Opens Android's usage access page at Odysseus (internet breaks need it). */
@Composable
fun UsageAccessButton() {
    val context = LocalContext.current
    OutlinedButton(
        onClick = {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${context.packageName}")))
            }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(10.dp),
    ) { Text("Give usage access") }
}

@Composable
private fun ReportRow(line: ReportLine) {
    val color = when (line.status) {
        Status.OK -> OdysseusColors.accent
        Status.WARN -> OdysseusColors.warn
        Status.FAIL -> OdysseusColors.fail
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
            Text("${line.area}: ${line.item}", color = OdysseusColors.ink, fontSize = 14.sp)
            if (line.detail.isNotBlank()) Text(line.detail, color = OdysseusColors.dim, fontSize = 12.sp)
        }
    }
    HorizontalDivider(color = OdysseusColors.line)
}

@Composable
private fun PinGate(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val creating = remember { !ResetPin.isSet(context) }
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
                pin.length < ResetPin.MIN_LENGTH -> message = "Use at least ${ResetPin.MIN_LENGTH} digits."
                pin != confirm -> message = "The two PINs do not match."
                else -> {
                    checking = true
                    val chosen = pin
                    scope.launch {
                        withContext(Dispatchers.Default) { ResetPin.set(context, chosen) }
                        checking = false
                        onUnlocked()
                    }
                }
            }
        } else {
            val wait = ResetPin.lockedFor(context)
            if (wait > 0) {
                message = "Too many wrong tries. Try again in ${wait / 60000 + 1} min."
            } else {
                checking = true
                val entered = pin
                scope.launch {
                    val ok = withContext(Dispatchers.Default) { ResetPin.check(context, entered) }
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
        Text(if (creating) "Create the reset PIN" else "Reset this phone", color = OdysseusColors.ink, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (creating) {
                "This PIN is the only way out of Odysseus: entering it erases the phone. At least ${ResetPin.MIN_LENGTH} digits. " +
                    "Give it to someone you trust if you want the lock to hold against yourself."
            } else {
                "Enter the reset PIN."
            },
            color = OdysseusColors.dim,
            fontSize = 15.sp,
        )
        // Enter on the keyboard moves to the next box, and from the last one goes on.
        PinField("PIN", pin, last = !creating, onDone = ::submit) { pin = it }
        if (creating) PinField("Confirm PIN", confirm, last = true, onDone = ::submit) { confirm = it }
        if (message.isNotEmpty()) Text(message, color = OdysseusColors.warn, fontSize = 14.sp)
        Button(
            onClick = ::submit,
            enabled = !checking,
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (checking) "Checking..." else if (creating) "Save PIN" else "Continue") }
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

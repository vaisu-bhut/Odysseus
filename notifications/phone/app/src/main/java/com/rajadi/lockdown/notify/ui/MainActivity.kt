package com.rajadi.lockdown.notify.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.OutMessage
import com.rajadi.lockdown.notify.data.Outbox
import com.rajadi.lockdown.notify.data.Status
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.work.SendWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        Outbox.ensureLoaded(this)
        // Anything left from last time goes out as soon as there is signal.
        if (Outbox.hasPending(this)) SendWorker.enqueue(this)
        setContent { NotifyTheme { NotifyApp() } }
    }
}

@Composable
private fun NotifyApp() {
    val context = LocalContext.current
    var configured by remember { mutableStateOf(Config.load(context) != null) }
    var editing by remember { mutableStateOf(!configured) }
    if (editing) {
        SettingsScreen(
            canCancel = configured,
            onSaved = {
                configured = true
                editing = false
            },
            onCancel = { editing = false },
        )
    } else {
        WriteScreen(onSettings = { editing = true })
    }
}

// ---------------------------------------------------------------------- write

@Composable
private fun WriteScreen(onSettings: () -> Unit) {
    val context = LocalContext.current
    val items by Outbox.items.collectAsState()
    var text by remember { mutableStateOf("") }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("To your PC", color = NotifyColors.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onSettings) { Text("Settings", color = NotifyColors.dim) }
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(Outbox.MAX_TEXT) },
            placeholder = { Text("A note, a reminder, a link to look at later") },
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            supportingText = { Text("${text.length} / ${Outbox.MAX_TEXT}", color = NotifyColors.dim) },
        )
        Button(
            onClick = {
                val clean = text.trim()
                if (clean.isNotEmpty()) {
                    Outbox.add(context, clean)
                    SendWorker.enqueue(context)
                    text = ""
                }
            },
            enabled = text.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text("Send", fontSize = 17.sp) }

        Spacer(Modifier.height(6.dp))
        if (items.isEmpty()) {
            Text("Messages you send show up here and on your PC.", color = NotifyColors.dim, fontSize = 14.sp)
        }
        LazyColumn(Modifier.weight(1f)) {
            items(items.asReversed(), key = { it.id }) { message ->
                MessageRow(
                    message = message,
                    onRetry = {
                        Outbox.retry(context, message.id)
                        SendWorker.enqueue(context, now = true)
                    },
                )
                HorizontalDivider(color = NotifyColors.line)
            }
        }
    }
}

@Composable
private fun MessageRow(message: OutMessage, onRetry: () -> Unit) {
    val context = LocalContext.current
    val time = remember(message.sentAt, message.createdAt) {
        android.text.format.DateFormat.getTimeFormat(context).format(Date(message.sentAt ?: message.createdAt))
    }
    val (label, color) = when (message.status) {
        Status.SENT -> "Sent $time" to NotifyColors.accent
        Status.SENDING ->
            if (message.attempts > 1 && message.error != null) "Trying again: ${message.error}" to NotifyColors.warn
            else "Sending..." to NotifyColors.dim
        Status.QUEUED -> (message.error ?: "Waiting to send") to NotifyColors.warn
        Status.FAILED -> ("Not sent: " + (message.error ?: "refused")) to NotifyColors.fail
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(message.text, color = NotifyColors.ink, fontSize = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = color, fontSize = 13.sp, modifier = Modifier.weight(1f))
            if (message.status == Status.FAILED || (message.status == Status.QUEUED && message.error != null)) {
                TextButton(onClick = onRetry) { Text(if (message.status == Status.FAILED) "Retry" else "Try now") }
            }
        }
    }
}

// ---------------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(canCancel: Boolean, onSaved: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val saved = remember { Config.load(context) }
    var url by remember { mutableStateOf(saved?.url ?: "") }
    var token by remember { mutableStateOf(saved?.token ?: "") }
    var message by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    BackHandler(enabled = canCancel) { onCancel() }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Inbox settings", color = NotifyColors.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "The address and phone token come from the inbox setup on your PC. They can also be sent to the phone over USB (see the README), so the token never has to be typed.",
            color = NotifyColors.dim,
            fontSize = 14.sp,
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.trim() },
            label = { Text("Inbox address") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it.trim() },
            label = { Text("Phone token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (message.isNotEmpty()) Text(message, color = NotifyColors.warn, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = {
                    val problem = Config.problemWith(url, token)
                    if (problem != null) {
                        message = problem
                        return@OutlinedButton
                    }
                    checking = true
                    message = "Checking..."
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { InboxClient(InboxConfig(Config.normalize(url), token)).check() }
                        checking = false
                        message = result ?: "The inbox answered. Sending will confirm the token."
                    }
                },
                enabled = !checking,
                modifier = Modifier.weight(1f),
            ) { Text("Check") }
            Button(
                onClick = {
                    val problem = Config.problemWith(url, token)
                    if (problem != null) {
                        message = problem
                    } else {
                        Config.save(context, url, token)
                        Outbox.requeueFailed(context)
                        SendWorker.enqueue(context, now = true)
                        onSaved()
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("Save") }
        }
        if (canCancel) {
            Spacer(Modifier.width(1.dp))
            TextButton(onClick = onCancel) { Text("Back", color = NotifyColors.dim) }
        }
    }
}

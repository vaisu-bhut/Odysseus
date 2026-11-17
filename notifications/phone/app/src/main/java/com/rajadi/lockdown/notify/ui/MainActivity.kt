package com.rajadi.lockdown.notify.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.rajadi.lockdown.notify.Notifier
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.OutMessage
import com.rajadi.lockdown.notify.data.Outbox
import com.rajadi.lockdown.notify.data.Status
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.work.FetchWorker
import com.rajadi.lockdown.notify.work.SendWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class MainActivity : ComponentActivity() {
    private var openKey by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        Outbox.ensureLoaded(this)
        Incoming.ensureLoaded(this)
        openKey = intent?.getStringExtra(Notifier.EXTRA_OPEN)
        // Anything left from last time goes out as soon as there is signal.
        if (Outbox.hasPending(this)) SendWorker.enqueue(this)
        if (Config.load(this) != null) {
            FetchWorker.schedule(this)
            FetchWorker.checkSoon(this)
        }
        setContent { NotifyTheme { NotifyApp(openKey, onOpened = { openKey = null }) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openKey = intent.getStringExtra(Notifier.EXTRA_OPEN)
    }
}

private enum class Tab { INBOX, TO_PC }

@Composable
private fun NotifyApp(openKey: String?, onOpened: () -> Unit) {
    val context = LocalContext.current
    var configured by remember { mutableStateOf(Config.load(context) != null) }
    var editing by remember { mutableStateOf(!configured) }
    var tab by remember { mutableStateOf(Tab.INBOX) }
    var selected by remember { mutableStateOf<String?>(null) }

    // A tapped notification opens that message.
    LaunchedEffect(openKey) {
        if (openKey != null) {
            tab = Tab.INBOX
            selected = openKey
            onOpened()
        }
    }
    // On a normal phone, ask once to show notifications (Keeper grants this itself).
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    when {
        editing -> SettingsScreen(
            canCancel = configured,
            onSaved = {
                configured = true
                editing = false
            },
            onCancel = { editing = false },
        )
        selected != null -> MessageScreen(selected!!, onBack = { selected = null })
        else -> Column(androidx.compose.ui.Modifier.page(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TabsRow(tab, onTab = { tab = it }, onSettings = { editing = true })
            when (tab) {
                Tab.INBOX -> InboxList(onOpen = { selected = it })
                Tab.TO_PC -> WriteBody()
            }
        }
    }
}

@Composable
private fun TabsRow(tab: Tab, onTab: (Tab) -> Unit, onSettings: () -> Unit) {
    val incoming by Incoming.items.collectAsState()
    val unseen = incoming.count { !it.seen }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TabLabel("Inbox" + if (unseen > 0) " ($unseen)" else "", tab == Tab.INBOX) { onTab(Tab.INBOX) }
        Spacer(Modifier.width(18.dp))
        TabLabel("To your PC", tab == Tab.TO_PC) { onTab(Tab.TO_PC) }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onSettings) { Text("Settings", color = NotifyColors.dim) }
    }
}

@Composable
private fun TabLabel(text: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) NotifyColors.ink else NotifyColors.dim,
        fontSize = 22.sp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clickable(onClick = onClick).padding(vertical = 6.dp),
    )
}

// ---------------------------------------------------------------------- inbox

@Composable
private fun InboxList(onOpen: (String) -> Unit) {
    val items by Incoming.items.collectAsState()
    if (items.isEmpty()) {
        Text(
            "Messages from Gmail and Slack show up here. Right-away ones notify you; the rest wait for the digest at 12:00 and 18:00.",
            color = NotifyColors.dim,
            fontSize = 14.sp,
        )
        return
    }
    LazyColumn {
        items(items, key = { it.key }) { m ->
            InboxRow(m, onClick = { onOpen(m.key) })
            HorizontalDivider(color = NotifyColors.line)
        }
    }
}

@Composable
private fun InboxRow(m: InMessage, onClick: () -> Unit) {
    val context = LocalContext.current
    val time = remember(m.receivedAt) { shortTime(context, m.sentAt) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier.padding(top = 7.dp).size(8.dp)
                .background(if (m.priority == "now" && !m.seen) NotifyColors.accent else NotifyColors.night, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "${Notifier.label(m.platform)} · ${m.sender}",
                color = NotifyColors.ink,
                fontSize = 15.sp,
                fontWeight = if (m.seen) FontWeight.Normal else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(m.text, color = NotifyColors.dim, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(time, color = NotifyColors.dim, fontSize = 12.sp)
    }
}

@Composable
private fun MessageScreen(key: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val items by Incoming.items.collectAsState()
    val outbox by Outbox.items.collectAsState()
    val message = items.firstOrNull { it.key == key }
    var text by remember { mutableStateOf("") }
    BackHandler { onBack() }
    LaunchedEffect(key) { Incoming.markSeen(context, key) }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = onBack) { Text("Back", color = NotifyColors.dim) }
        if (message == null) {
            Text("This message is no longer on the phone.", color = NotifyColors.dim)
            return@Column
        }
        Text("${Notifier.label(message.platform)} · ${message.chat}", color = NotifyColors.dim, fontSize = 13.sp)
        Text(message.sender, color = NotifyColors.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(fullTime(context, message.sentAt), color = NotifyColors.dim, fontSize = 13.sp)
        SelectionContainer { Text(message.text, color = NotifyColors.ink, fontSize = 16.sp) }

        val replies = outbox.filter { it.kind == Kind.REPLY && it.replyTo == key }
        if (replies.isNotEmpty()) {
            HorizontalDivider(color = NotifyColors.line)
            replies.forEach { ReplyRow(it, message.platform) }
        }

        if (message.canReply) {
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(Outbox.MAX_TEXT) },
                placeholder = { Text("Reply on ${Notifier.label(message.platform)}") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
            )
            Button(
                onClick = {
                    val clean = text.trim()
                    if (clean.isNotEmpty()) {
                        Outbox.add(context, clean, Kind.REPLY, replyTo = key)
                        SendWorker.enqueue(context)
                        text = ""
                    }
                },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(10.dp),
            ) { Text("Send reply") }
        } else {
            Text("Replies to this message are not possible from the phone.", color = NotifyColors.dim, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ReplyRow(reply: OutMessage, platform: String) {
    val context = LocalContext.current
    val where = Notifier.label(platform)
    val (label, color) = when {
        reply.status == Status.FAILED -> ("Not sent: " + (reply.error ?: "refused")) to NotifyColors.fail
        reply.status != Status.SENT -> (reply.error ?: "Waiting to send") to NotifyColors.warn
        reply.remoteStatus == "sent" -> "Sent on $where" to NotifyColors.accent
        reply.remoteStatus == "failed" -> ("$where did not take it: " + (reply.remoteError ?: "unknown error")) to NotifyColors.fail
        else -> "On its way to $where" to NotifyColors.dim
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text("You: " + reply.text, color = NotifyColors.ink, fontSize = 15.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label · ${shortTime(context, reply.createdAt)}", color = color, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (reply.status == Status.FAILED) {
                TextButton(onClick = {
                    Outbox.retry(context, reply.id)
                    SendWorker.enqueue(context, now = true)
                }) { Text("Retry") }
            }
        }
    }
}

// ---------------------------------------------------------------------- to PC

@Composable
private fun WriteBody() {
    val context = LocalContext.current
    val all by Outbox.items.collectAsState()
    val notes = all.filter { it.kind == Kind.NOTE }
    var text by remember { mutableStateOf("") }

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
    if (notes.isEmpty()) {
        Text("Notes you send show up here and on your PC.", color = NotifyColors.dim, fontSize = 14.sp)
    }
    LazyColumn {
        items(notes.asReversed(), key = { it.id }) { message ->
            NoteRow(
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

@Composable
private fun NoteRow(message: OutMessage, onRetry: () -> Unit) {
    val context = LocalContext.current
    val time = remember(message.sentAt, message.createdAt) { shortTime(context, message.sentAt ?: message.createdAt) }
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

private fun shortTime(context: android.content.Context, ms: Long): String {
    val today = android.text.format.DateUtils.isToday(ms)
    return if (today) android.text.format.DateFormat.getTimeFormat(context).format(Date(ms))
    else android.text.format.DateFormat.getMediumDateFormat(context).format(Date(ms))
}

private fun fullTime(context: android.content.Context, ms: Long): String =
    android.text.format.DateFormat.getMediumDateFormat(context).format(Date(ms)) + ", " +
        android.text.format.DateFormat.getTimeFormat(context).format(Date(ms))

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
                        FetchWorker.schedule(context)
                        FetchWorker.checkSoon(context)
                        onSaved()
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("Save") }
        }
        if (canCancel) {
            TextButton(onClick = onCancel) { Text("Back", color = NotifyColors.dim) }
        }
    }
}

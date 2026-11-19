package com.rajadi.lockdown.notify.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rajadi.lockdown.notify.Notifier
import com.rajadi.lockdown.notify.data.CheckStatus
import com.rajadi.lockdown.notify.data.Config
import com.rajadi.lockdown.notify.data.InMessage
import com.rajadi.lockdown.notify.data.InboxConfig
import com.rajadi.lockdown.notify.data.Incoming
import com.rajadi.lockdown.notify.data.Kind
import com.rajadi.lockdown.notify.data.OutMessage
import com.rajadi.lockdown.notify.data.Outbox
import com.rajadi.lockdown.notify.data.Status
import com.rajadi.lockdown.notify.net.InboxClient
import com.rajadi.lockdown.notify.work.DigestWorker
import com.rajadi.lockdown.notify.work.FetchWorker
import com.rajadi.lockdown.notify.work.SendWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class MainActivity : ComponentActivity() {
    private var openKey by mutableStateOf<String?>(null)

    /** Goes up each time the app comes to the front, so the screen can react to being opened. */
    private var starts by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        Outbox.ensureLoaded(this)
        Incoming.ensureLoaded(this)
        CheckStatus.ensureLoaded(this)
        // A tapped notification opens its message once: not again when the phone is turned or the
        // app is reopened from the recent apps.
        val fresh = savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        if (fresh) openKey = intent.getStringExtra(Notifier.EXTRA_OPEN)
        intent.removeExtra(Notifier.EXTRA_OPEN)
        if (Config.load(this) != null) {
            FetchWorker.schedule(this)
            FetchWorker.checkSoon(this)
            DigestWorker.schedule(this)
        }
        setContent { NotifyTheme { NotifyApp(openKey, starts, onOpened = { openKey = null }) } }
    }

    override fun onStart() {
        super.onStart()
        starts++
        // Anything left over goes out as soon as there is signal, even if it was sitting out a long
        // retry delay. Throttled inside, so coming back to the app often costs nothing.
        SendWorker.nudge(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openKey = intent.getStringExtra(Notifier.EXTRA_OPEN)
        intent.removeExtra(Notifier.EXTRA_OPEN)
        setIntent(intent)
    }
}

private enum class Tab { INBOX, TO_PC }

/**
 * Every screen has a way back, nothing has to be set up before a note to the PC can be written
 * (it waits on the phone), and typed text survives switching tabs, opening Settings and turning
 * the phone. Every screen scrolls, so nothing is out of reach with a large font or the keyboard open.
 */
@Composable
private fun NotifyApp(openKey: String?, starts: Int, onOpened: () -> Unit) {
    val context = LocalContext.current
    val drafts = rememberSaveableStateHolder()
    // Follows the settings, so a setup sent over USB while the app is open shows at once.
    val config by Config.observe(context).collectAsState()
    val configured = config != null
    var editing by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf(Tab.INBOX) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var pcDraft by rememberSaveable { mutableStateOf("") }
    var answers by remember { mutableIntStateOf(0) }

    // A tapped notification opens that message; the summary and the digest open the Inbox list.
    LaunchedEffect(openKey) {
        if (openKey != null) {
            editing = false
            tab = Tab.INBOX
            selected = openKey.ifEmpty { null }
            onOpened()
        }
    }
    // On a normal phone, ask once to show notifications (Keeper grants this itself).
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { answers++ }
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    // Looked at again each time the app comes back, for example from Android's settings.
    val notificationsOn = remember(starts, answers) { Notifier.allowed(context) }

    // The Inbox list on screen: what the notifications were saying is in front of you now, so they go.
    // Not while a tapped notification is still opening its message: the list is not what you see.
    val inboxShown = openKey == null && !editing && selected == null && tab == Tab.INBOX
    LaunchedEffect(inboxShown, starts) {
        if (inboxShown) {
            Incoming.clearShade(context)
            Notifier.refresh(context)
        }
    }

    when {
        editing -> SettingsScreen(onDone = { editing = false })
        selected != null -> {
            val key = selected!!
            // Each message keeps its own half-written reply.
            drafts.SaveableStateProvider("reply:$key") { MessageScreen(key, onBack = { selected = null }) }
        }
        else -> MainScreen(
            tab = tab,
            configured = configured,
            notificationsOn = notificationsOn,
            pcDraft = pcDraft,
            onPcDraft = { pcDraft = it },
            onTab = { tab = it },
            onOpen = { selected = it },
            onSettings = { editing = true },
        )
    }
}

/** Both tabs in one list, so the messages are never squeezed out by what is above them. */
@Composable
private fun MainScreen(
    tab: Tab,
    configured: Boolean,
    notificationsOn: Boolean,
    pcDraft: String,
    onPcDraft: (String) -> Unit,
    onTab: (Tab) -> Unit,
    onOpen: (String) -> Unit,
    onSettings: () -> Unit,
) {
    val context = LocalContext.current
    val incoming by Incoming.items.collectAsState()
    val outbox by Outbox.items.collectAsState()
    val last by CheckStatus.last.collectAsState()
    val notesProblem by Outbox.problem.collectAsState()
    val inboxProblem by Incoming.problem.collectAsState()
    val unseen = incoming.count { !it.seen }
    val notes = outbox.filter { it.kind == Kind.NOTE }.asReversed()

    LazyColumn(Modifier.page()) {
        item(key = "tabs") { TabsRow(tab, unseen, onTab, onSettings) }
        // Trouble with the phone's own copy is said out loud, never hidden behind an empty list.
        notesProblem?.let { problem -> item(key = "notes-problem") { Problem(problem, onDismiss = Outbox::dismissProblem) } }
        inboxProblem?.let { problem -> item(key = "inbox-problem") { Problem(problem, onDismiss = Incoming::dismissProblem) } }
        if (!configured) {
            item(key = "setup") {
                Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Not set up yet: no messages come in, and notes to your PC wait on this phone until Settings has the inbox address.",
                        color = NotifyColors.warn, fontSize = 13.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onSettings) { Text("Set up", maxLines = 1) }
                }
            }
        }
        when (tab) {
            Tab.INBOX -> {
                val problem = last?.problem
                if (configured && problem != null) {
                    item(key = "check") {
                        Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Last check ${shortTime(context, last!!.at)}: $problem",
                                color = NotifyColors.warn, fontSize = 13.sp, modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { FetchWorker.checkSoon(context) }) { Text("Check now", maxLines = 1) }
                        }
                    }
                }
                if (configured && !notificationsOn) {
                    item(key = "notifications-off") {
                        Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Notifications are off: new messages show only here, and there is no digest.",
                                color = NotifyColors.warn, fontSize = 13.sp, modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { openNotificationSettings(context) }) { Text("Turn on", maxLines = 1) }
                        }
                    }
                }
                if (incoming.isEmpty()) {
                    item(key = "inbox-empty") {
                        Text(
                            "Messages from Gmail and Slack show up here. Right-away ones notify you; the rest wait for the digest at 12:00 and 18:00.",
                            color = NotifyColors.dim,
                            fontSize = 14.sp,
                        )
                    }
                }
                items(incoming, key = { "in:" + it.key }) { m ->
                    InboxRow(m, onClick = { onOpen(m.key) })
                    HorizontalDivider(color = NotifyColors.line)
                }
            }
            Tab.TO_PC -> {
                item(key = "pc-write") { WriteBox(pcDraft, onPcDraft) }
                if (notes.isEmpty()) {
                    item(key = "pc-empty") {
                        Text("Notes you send show up here and on your PC.", color = NotifyColors.dim, fontSize = 14.sp)
                    }
                }
                items(notes, key = { "pc:" + it.id }) { message ->
                    NoteRow(
                        message = message,
                        onRetry = {
                            Outbox.retry(context, message.id)
                            SendWorker.enqueue(context)
                        },
                    )
                    HorizontalDivider(color = NotifyColors.line)
                }
            }
        }
    }
}

@Composable
private fun Problem(text: String, onDismiss: () -> Unit) {
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = NotifyColors.fail, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss) { Text("OK", maxLines = 1) }
    }
}

/** Android's notification settings for this app. On a phone locked by Keeper this may be blocked; then nothing happens. */
private fun openNotificationSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TabsRow(tab: Tab, unseen: Int, onTab: (Tab) -> Unit, onSettings: () -> Unit) {
    // Settings keeps its full width; with a large font the two tabs wrap onto two lines instead.
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            TabLabel("Inbox" + if (unseen > 0) " ($unseen)" else "", tab == Tab.INBOX) { onTab(Tab.INBOX) }
            TabLabel("To your PC", tab == Tab.TO_PC) { onTab(Tab.TO_PC) }
        }
        TextButton(onClick = onSettings) { Text("Settings", color = NotifyColors.dim, maxLines = 1, softWrap = false) }
    }
}

@Composable
private fun TabLabel(text: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) NotifyColors.ink else NotifyColors.dim,
        fontSize = 22.sp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.clickable(onClick = onClick).padding(vertical = 6.dp),
    )
}

// ---------------------------------------------------------------------- inbox

@Composable
private fun InboxRow(m: InMessage, onClick: () -> Unit) {
    val context = LocalContext.current
    val time = remember(m.sentAt) { shortTime(context, m.sentAt) }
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
        Text(time, color = NotifyColors.dim, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun MessageScreen(key: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val items by Incoming.items.collectAsState()
    val outbox by Outbox.items.collectAsState()
    val message = items.firstOrNull { it.key == key }
    var text by rememberSaveable { mutableStateOf("") }
    BackHandler { onBack() }
    LaunchedEffect(key) {
        Incoming.markSeen(context, key)
        // Read: its notification goes, and the summary and digest count one fewer.
        Notifier.refresh(context)
    }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = onBack) { Text("Back", color = NotifyColors.dim, maxLines = 1) }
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
                maxLines = 6,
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
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
            ) { Text("Send reply", maxLines = 1) }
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
        // The inbox can no longer report on it (address changed, or past its 30 days).
        reply.remoteStatus == Outbox.UNKNOWN_RESULT -> (reply.remoteError ?: "No result from $where.") to NotifyColors.dim
        else -> "On its way to $where" to NotifyColors.dim
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text("You: " + reply.text, color = NotifyColors.ink, fontSize = 15.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label · ${shortTime(context, reply.createdAt)}", color = color, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (reply.status == Status.FAILED) {
                TextButton(onClick = {
                    Outbox.retry(context, reply.id)
                    SendWorker.enqueue(context)
                }) { Text("Retry", maxLines = 1) }
            }
        }
    }
}

// ---------------------------------------------------------------------- to PC

@Composable
private fun WriteBox(text: String, onText: (String) -> Unit) {
    val context = LocalContext.current
    Column(Modifier.padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { onText(it.take(Outbox.MAX_TEXT)) },
            placeholder = { Text("A note, a reminder, a link to look at later") },
            maxLines = 8,
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            supportingText = { Text("${text.length} / ${Outbox.MAX_TEXT}", color = NotifyColors.dim) },
        )
        Button(
            onClick = {
                val clean = text.trim()
                if (clean.isNotEmpty()) {
                    Outbox.add(context, clean)
                    SendWorker.enqueue(context)
                    onText("")
                }
            },
            enabled = text.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            shape = RoundedCornerShape(10.dp),
        ) { Text("Send", fontSize = 17.sp, maxLines = 1) }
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
                TextButton(onClick = onRetry) { Text(if (message.status == Status.FAILED) "Retry" else "Try now", maxLines = 1) }
            }
        }
    }
}

private fun shortTime(context: Context, ms: Long): String =
    if (DateUtils.isToday(ms)) DateFormat.getTimeFormat(context).format(Date(ms))
    else DateFormat.getMediumDateFormat(context).format(Date(ms))

private fun fullTime(context: Context, ms: Long): String =
    DateFormat.getMediumDateFormat(context).format(Date(ms)) + ", " + DateFormat.getTimeFormat(context).format(Date(ms))

// ---------------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val stored = remember { Config.stored(context) }
    var url by rememberSaveable { mutableStateOf(stored?.url ?: "") }
    var token by rememberSaveable { mutableStateOf(stored?.token ?: "") }
    var message by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // The app works without settings (notes wait on the phone), so this screen can always be left.
    BackHandler { onDone() }

    fun save() {
        val problem = Config.problemWith(url, token)
        if (problem != null) {
            message = problem
            return
        }
        // Same steps as a setup over USB (ConfigReceiver). The main screen follows through Config.observe.
        Config.save(context, url, token)
        SendWorker.enqueue(context)
        FetchWorker.schedule(context)
        FetchWorker.checkSoon(context)
        DigestWorker.schedule(context)
        // A new address drops the old inbox's messages, and with them their notifications.
        Notifier.refresh(context)
        onDone()
    }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onDone) { Text("Back", color = NotifyColors.dim, fontSize = 16.sp, maxLines = 1) }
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
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it.trim() },
            label = { Text("Phone token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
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
                        message = result ?: "The inbox answered and accepted the token."
                    }
                },
                enabled = !checking,
                modifier = Modifier.weight(1f),
            ) { Text("Check", maxLines = 1) }
            Button(onClick = { save() }, modifier = Modifier.weight(1f)) { Text("Save", maxLines = 1) }
        }
    }
}

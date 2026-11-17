package com.rajadi.lockdown.notes.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rajadi.lockdown.notes.audio.Player
import com.rajadi.lockdown.notes.audio.Recorder
import com.rajadi.lockdown.notes.data.Config
import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NoteLogic
import com.rajadi.lockdown.notes.data.Notes
import com.rajadi.lockdown.notes.data.NotesConfig
import com.rajadi.lockdown.notes.net.NotesClient
import com.rajadi.lockdown.notes.work.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        Notes.ensureLoaded(this)
        // Anything not yet on the server goes as soon as there is signal.
        if (NoteLogic.nextToSync(Notes.items.value) != null) SyncWorker.enqueue(this)
        setContent { NotesTheme { NotesApp() } }
    }
}

// Screens, as a saved string so they survive the app being sent to the background.
private const val LIST = "list"
private const val NEW = "new"
private const val RECORD = "record"
private const val SETTINGS = "settings"
private const val EDIT = "edit:"
private const val VOICE = "voice:"

@Composable
private fun NotesApp() {
    val context = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(if (Config.load(context) == null) SETTINGS else LIST) }
    val back = { screen = LIST }
    when {
        screen == LIST -> ListScreen(
            onOpen = { screen = if (it.kind == NoteKind.VOICE) VOICE + it.id else EDIT + it.id },
            onWrite = { screen = NEW },
            onRecord = { screen = RECORD },
            onSettings = { screen = SETTINGS },
        )
        screen == NEW -> EditScreen(null, onDone = back)
        screen.startsWith(EDIT) -> EditScreen(screen.removePrefix(EDIT), onDone = back)
        screen == RECORD -> RecordScreen(onDone = back)
        screen.startsWith(VOICE) -> VoiceScreen(screen.removePrefix(VOICE), onDone = back)
        else -> SettingsScreen(canCancel = Config.load(context) != null, onDone = back)
    }
}

// ---------------------------------------------------------------------- list

@Composable
private fun ListScreen(onOpen: (Note) -> Unit, onWrite: () -> Unit, onRecord: () -> Unit, onSettings: () -> Unit) {
    val all by Notes.items.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(all, query) { NoteLogic.visible(all, query) }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Notes", color = NotesColors.ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onSettings) { Text("Settings", color = NotesColors.dim) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onWrite, modifier = Modifier.weight(1f).height(54.dp), shape = RoundedCornerShape(12.dp)) {
                Text("Write", fontSize = 17.sp)
            }
            OutlinedButton(onClick = onRecord, modifier = Modifier.weight(1f).height(54.dp), shape = RoundedCornerShape(12.dp)) {
                Text("Record", fontSize = 17.sp, color = NotesColors.ink)
            }
        }
        if (all.any { !it.deleted }) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        SyncLine(all)
        when {
            all.none { !it.deleted } -> Text("No notes yet. Write one, or record one.", color = NotesColors.dim, fontSize = 15.sp)
            shown.isEmpty() -> Text("No notes match.", color = NotesColors.dim, fontSize = 15.sp)
        }
        LazyColumn {
            items(shown, key = { it.id }) { note ->
                NoteRow(note, onClick = { onOpen(note) })
                HorizontalDivider(color = NotesColors.line)
            }
        }
    }
}

@Composable
private fun SyncLine(all: List<Note>) {
    val context = LocalContext.current
    val waiting = NoteLogic.waiting(all)
    val refused = all.firstOrNull { !it.synced && it.syncError != null }
    when {
        Config.load(context) == null ->
            Text("Not set up yet: notes stay on this phone until Settings has the notes address.", color = NotesColors.warn, fontSize = 13.sp)
        refused != null -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Not synced: ${refused.syncError}", color = NotesColors.fail, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                Notes.clearErrors(context)
                SyncWorker.enqueue(context)
            }) { Text("Retry") }
        }
        waiting > 0 -> Text(
            if (waiting == 1) "1 change waiting to sync" else "$waiting changes waiting to sync",
            color = NotesColors.dim, fontSize = 13.sp,
        )
        else -> Unit
    }
}

@Composable
private fun NoteRow(note: Note, onClick: () -> Unit) {
    val context = LocalContext.current
    val time = remember(note.updatedAt) { shortTime(context, note.updatedAt) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 11.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(NoteLogic.title(note), color = NotesColors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val second = if (note.kind == NoteKind.VOICE) {
                "Voice, " + NoteLogic.duration(note.durationMs) + NoteLogic.preview(note).let { if (it.isEmpty()) "" else " · $it" }
            } else {
                NoteLogic.preview(note)
            }
            if (second.isNotEmpty()) {
                Text(second, color = NotesColors.dim, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(time, color = NotesColors.dim, fontSize = 12.sp)
            if (!note.synced) {
                // Not on the server yet (amber), or refused (red).
                Spacer(Modifier.height(5.dp))
                Box(Modifier.size(7.dp).background(if (note.syncError != null) NotesColors.fail else NotesColors.warn, CircleShape))
            }
        }
    }
}

// ---------------------------------------------------------------------- writing

@Composable
private fun EditScreen(id: String?, onDone: () -> Unit) {
    val context = LocalContext.current
    val noteId = rememberSaveable { id ?: Notes.newId() }
    val existing = remember(noteId) { Notes.get(context, noteId) }
    var text by rememberSaveable { mutableStateOf(existing?.text ?: "") }
    var confirmDelete by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(false) }

    // Saved on the phone as you go (a moment after you stop typing), and synced when you leave.
    fun save(sync: Boolean) {
        if (gone) return
        val clean = text.trimEnd()
        val current = Notes.get(context, noteId)
        when {
            current == null -> if (clean.isNotBlank()) Notes.addText(context, clean, noteId)
            current.deleted -> return
            clean.isBlank() -> Unit // an emptied note keeps its last text; Delete removes it
            else -> Notes.updateText(context, noteId, clean)
        }
        if (sync && Notes.get(context, noteId)?.synced == false) SyncWorker.enqueue(context)
    }
    LaunchedEffect(text) {
        delay(1500)
        save(sync = false)
    }
    DisposableEffect(Unit) { onDispose { save(sync = true) } }
    BackHandler {
        save(sync = true)
        onDone()
    }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                save(sync = true)
                onDone()
            }) { Text("Done", color = NotesColors.accent, fontSize = 16.sp) }
            Spacer(Modifier.weight(1f))
            if (Notes.get(context, noteId) != null) {
                TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = NotesColors.fail) }
            }
        }
        if (confirmDelete) {
            DeleteConfirm(
                onDelete = {
                    gone = true
                    Notes.delete(context, noteId)
                    SyncWorker.enqueue(context)
                    onDone()
                },
                onKeep = { confirmDelete = false },
            )
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(NoteLogic.MAX_TEXT) },
            placeholder = { Text("Write. The first line is the title.") },
            textStyle = TextStyle(fontSize = 17.sp, color = NotesColors.ink),
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
        if (text.length > NoteLogic.MAX_TEXT - 2000) {
            Text("${text.length} / ${NoteLogic.MAX_TEXT}", color = NotesColors.warn, fontSize = 12.sp)
        }
    }
}

@Composable
private fun DeleteConfirm(onDelete: () -> Unit, onKeep: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Delete this note? It goes from this phone and from your PC.", color = NotesColors.warn, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onKeep, modifier = Modifier.weight(1f)) { Text("Keep") }
            Button(
                onClick = onDelete,
                colors = ButtonDefaults.buttonColors(containerColor = NotesColors.fail),
                modifier = Modifier.weight(1f),
            ) { Text("Delete") }
        }
    }
}

// ---------------------------------------------------------------------- recording

@Composable
private fun RecordScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val recorder = remember { Recorder(context) }
    val player = remember { Player() }
    val id = rememberSaveable { Notes.newId() }
    var phase by rememberSaveable { mutableStateOf("ready") } // ready, recording, done
    var durationMs by rememberSaveable { mutableStateOf(0L) }
    var caption by rememberSaveable { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var elapsed by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }

    fun stop() {
        val length = recorder.stop()
        if (length == null || length < 700) {
            message = "That was too short to keep. Try again."
            phase = "ready"
        } else {
            durationMs = length
            phase = "done"
        }
    }

    fun start() {
        message = ""
        if (recorder.start(Notes.audioFile(context, id), onLimit = { stop() })) {
            phase = "recording"
        } else {
            message = "Could not use the microphone. Another app may be using it."
        }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            start()
        } else {
            message = "The microphone is not allowed. On a phone locked by Keeper: Admin > Allow permission prompts, then try again."
        }
    }

    fun discard() {
        recorder.cancel()
        player.stop()
        Notes.audioFile(context, id).delete()
        onDone()
    }

    LaunchedEffect(phase) {
        while (phase == "recording") {
            elapsed = recorder.elapsedMs
            delay(250)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            player.stop()
            // Leaving mid-recording keeps nothing half-made.
            if (recorder.recording) recorder.cancel()
        }
    }
    BackHandler {
        if (phase == "done") {
            // Going back after recording keeps it: a note is easy to delete and hard to say again.
            player.stop()
            Notes.addVoice(context, id, durationMs, caption.trim())
            SyncWorker.enqueue(context)
            onDone()
        } else {
            discard()
        }
    }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { discard() }) { Text(if (phase == "done") "Discard" else "Cancel", color = NotesColors.dim) }
            Spacer(Modifier.weight(1f))
        }
        Text(
            when (phase) {
                "recording" -> NoteLogic.duration(elapsed)
                "done" -> NoteLogic.duration(durationMs)
                else -> "Voice note"
            },
            color = NotesColors.ink, fontSize = 40.sp, fontWeight = FontWeight.Light,
        )
        when (phase) {
            "ready" -> {
                Button(
                    onClick = {
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                        else askMic.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = NotesColors.fail),
                    modifier = Modifier.size(132.dp),
                ) { Text("Record", fontSize = 18.sp, color = NotesColors.night) }
                Text("Up to ${Recorder.MAX_MS / 60000} minutes.", color = NotesColors.dim, fontSize = 13.sp)
            }
            "recording" -> Button(
                onClick = { stop() },
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = NotesColors.ink),
                modifier = Modifier.size(132.dp),
            ) { Text("Stop", fontSize = 18.sp, color = NotesColors.night) }
            else -> {
                OutlinedButton(onClick = {
                    if (playing) {
                        player.stop()
                        playing = false
                    } else {
                        playing = player.play(Notes.audioFile(context, id)) { playing = false }
                    }
                }) { Text(if (playing) "Stop" else "Play it back", color = NotesColors.ink) }
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it.take(NoteLogic.MAX_TEXT) },
                    label = { Text("Caption (optional)") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                )
                Button(
                    onClick = {
                        player.stop()
                        Notes.addVoice(context, id, durationMs, caption.trim())
                        SyncWorker.enqueue(context)
                        onDone()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Save", fontSize = 17.sp) }
            }
        }
        if (message.isNotEmpty()) Text(message, color = NotesColors.warn, fontSize = 14.sp)
    }
}

// ---------------------------------------------------------------------- a voice note

@Composable
private fun VoiceScreen(id: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val all by Notes.items.collectAsState()
    val note = all.firstOrNull { it.id == id && !it.deleted }
    val player = remember { Player() }
    var playing by remember { mutableStateOf(false) }
    var caption by rememberSaveable { mutableStateOf(note?.text ?: "") }
    var confirmDelete by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(false) }

    fun save() {
        if (gone || note == null) return
        if (caption.trimEnd() != note.text) {
            Notes.updateText(context, id, caption.trimEnd())
            SyncWorker.enqueue(context)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            player.stop()
            save()
        }
    }
    BackHandler {
        save()
        onDone()
    }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                save()
                onDone()
            }) { Text("Done", color = NotesColors.accent, fontSize = 16.sp) }
            Spacer(Modifier.weight(1f))
            if (note != null) TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = NotesColors.fail) }
        }
        if (note == null) {
            Text("This note is no longer on the phone.", color = NotesColors.dim)
            return@Column
        }
        if (confirmDelete) {
            DeleteConfirm(
                onDelete = {
                    gone = true
                    player.stop()
                    Notes.delete(context, id)
                    SyncWorker.enqueue(context)
                    onDone()
                },
                onKeep = { confirmDelete = false },
            )
        }
        Text(fullTime(context, note.createdAt), color = NotesColors.dim, fontSize = 13.sp)
        val file = Notes.audioFile(context, id)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    if (playing) {
                        player.stop()
                        playing = false
                    } else {
                        playing = player.play(file) { playing = false }
                    }
                },
                enabled = file.exists(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.height(52.dp),
            ) { Text(if (playing) "Stop" else "Play", fontSize = 17.sp) }
            Spacer(Modifier.width(14.dp))
            Text(NoteLogic.duration(note.durationMs), color = NotesColors.ink, fontSize = 20.sp)
        }
        if (!file.exists()) Text("The recording is not on this phone. Settings > Restore brings it back.", color = NotesColors.warn, fontSize = 13.sp)
        OutlinedTextField(
            value = caption,
            onValueChange = { caption = it.take(NoteLogic.MAX_TEXT) },
            label = { Text("Caption") },
            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
        )
    }
}

// ---------------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(canCancel: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current
    val saved = remember { Config.load(context) }
    var url by remember { mutableStateOf(saved?.url ?: "") }
    var token by remember { mutableStateOf(saved?.token ?: "") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    BackHandler(enabled = canCancel) { onDone() }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Notes settings", color = NotesColors.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Notes are kept on this phone and copied to your own notes service, where Calm Inbox on the PC shows them. " +
                "The address and phone token come from its setup; they can also be sent over USB (see the README).",
            color = NotesColors.dim,
            fontSize = 14.sp,
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.trim() },
            label = { Text("Notes address") },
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
        if (message.isNotEmpty()) Text(message, color = NotesColors.warn, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = {
                    val problem = Config.problemWith(url, token)
                    if (problem != null) {
                        message = problem
                        return@OutlinedButton
                    }
                    busy = true
                    message = "Checking..."
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { NotesClient(NotesConfig(Config.normalize(url), token)).check() }
                        busy = false
                        message = result ?: "The notes service answered. Syncing will confirm the token."
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) { Text("Check") }
            Button(
                onClick = {
                    val problem = Config.problemWith(url, token)
                    if (problem != null) {
                        message = problem
                    } else {
                        Config.save(context, url, token)
                        Notes.clearErrors(context)
                        SyncWorker.enqueue(context)
                        onDone()
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("Save") }
        }
        if (saved != null) {
            HorizontalDivider(color = NotesColors.line)
            Text(
                "A new or reset phone: bring your notes back from the notes service. Notes already here are kept.",
                color = NotesColors.dim,
                fontSize = 14.sp,
            )
            OutlinedButton(
                onClick = {
                    busy = true
                    message = "Restoring..."
                    scope.launch {
                        message = withContext(Dispatchers.IO) { restore(context, saved) }
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Restore notes") }
        }
        if (canCancel) TextButton(onClick = onDone) { Text("Back", color = NotesColors.dim) }
    }
}

/** Every note from the notes service onto this phone, with its recording. */
private fun restore(context: Context, config: NotesConfig): String {
    val client = NotesClient(config)
    var after = ""
    var notes = 0
    var missing = 0
    return try {
        var pages = 0
        while (pages++ < 500) {
            val page = client.list(after)
            Notes.merge(context, page.notes)
            for (n in page.notes) {
                if (n.deleted) continue
                notes++
                val file = Notes.audioFile(context, n.id)
                if (n.kind == NoteKind.VOICE && !file.exists() && !client.downloadAudio(n.id, file)) missing++
            }
            if (!page.more) break
            after = page.cursor
        }
        when {
            notes == 0 -> "Nothing to restore: the notes service has no notes."
            missing > 0 -> "Restored $notes notes. $missing recordings could not be downloaded; try again later."
            else -> "Restored $notes notes."
        }
    } catch (e: IOException) {
        "Could not reach the notes service. Try again with signal."
    }
}

private fun shortTime(context: Context, ms: Long): String =
    if (DateUtils.isToday(ms)) DateFormat.getTimeFormat(context).format(Date(ms))
    else DateFormat.getMediumDateFormat(context).format(Date(ms))

private fun fullTime(context: Context, ms: Long): String =
    DateFormat.getMediumDateFormat(context).format(Date(ms)) + ", " + DateFormat.getTimeFormat(context).format(Date(ms))

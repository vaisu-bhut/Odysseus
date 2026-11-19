package com.rajadi.lockdown.notes.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.rajadi.lockdown.notes.audio.Player
import com.rajadi.lockdown.notes.audio.Recorder
import com.rajadi.lockdown.notes.data.Config
import com.rajadi.lockdown.notes.data.Note
import com.rajadi.lockdown.notes.data.NoteKind
import com.rajadi.lockdown.notes.data.NoteLogic
import com.rajadi.lockdown.notes.data.Notes
import com.rajadi.lockdown.notes.data.NotesConfig
import com.rajadi.lockdown.notes.data.SyncStatus
import com.rajadi.lockdown.notes.net.NotesClient
import com.rajadi.lockdown.notes.work.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        Notes.ensureLoaded(this)
        SyncStatus.ensureLoaded(this)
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

/**
 * Every screen has a way back (a button at the top left, and the system Back), nothing needs
 * setting up before notes can be written, and every screen scrolls, so nothing is out of reach
 * with a large font, the phone turned, or the keyboard open.
 */
@Composable
private fun NotesApp() {
    var screen by rememberSaveable { mutableStateOf(LIST) }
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
        screen == RECORD -> RecordScreen(onDone = back, onKeptInBackground = { screen = VOICE + it })
        screen.startsWith(VOICE) -> VoiceScreen(screen.removePrefix(VOICE), onDone = back)
        else -> SettingsScreen(onDone = back)
    }
}

// ---------------------------------------------------------------------- list

@Composable
private fun ListScreen(onOpen: (Note) -> Unit, onWrite: () -> Unit, onRecord: () -> Unit, onSettings: () -> Unit) {
    val context = LocalContext.current
    val all by Notes.items.collectAsState()
    val unsaved by Notes.unsaved.collectAsState()
    val damaged by Notes.damaged.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(all, query) { NoteLogic.visible(all, query) }
    val anyNotes = all.any { !it.deleted }

    // One list for everything, so the notes are never squeezed out by the buttons above them.
    LazyColumn(Modifier.page()) {
        item(key = "head") {
            Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Notes", color = NotesColors.ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = onSettings) { Text("Settings", color = NotesColors.dim, maxLines = 1) }
            }
        }
        item(key = "actions") {
            Row(Modifier.padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onWrite, modifier = Modifier.weight(1f).heightIn(min = 54.dp), shape = RoundedCornerShape(12.dp)) {
                    Text("Write", fontSize = 17.sp, maxLines = 1)
                }
                OutlinedButton(onClick = onRecord, modifier = Modifier.weight(1f).heightIn(min = 54.dp), shape = RoundedCornerShape(12.dp)) {
                    Text("Record", fontSize = 17.sp, color = NotesColors.ink, maxLines = 1)
                }
            }
        }
        if (anyNotes) {
            item(key = "search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                )
            }
        }
        // Trouble with the notes file on this phone comes first: it matters more than syncing.
        if (unsaved) {
            item(key = "full") {
                Text(
                    "Phone storage is full: the latest changes are not saved on the phone yet. Free some space.",
                    color = NotesColors.fail, fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp),
                )
            }
        }
        if (damaged) {
            item(key = "damaged") {
                Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "The notes file is damaged. Settings > Restore brings your synced notes back.",
                        color = NotesColors.fail, fontSize = 13.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { Notes.dismissDamaged(context) }) { Text("OK", maxLines = 1) }
                }
            }
        }
        item(key = "sync") { SyncLine(all, onSettings) }
        when {
            !anyNotes -> item(key = "empty") { Text("No notes yet. Write one, or record one.", color = NotesColors.dim, fontSize = 15.sp) }
            shown.isEmpty() -> item(key = "none") { Text("No notes match.", color = NotesColors.dim, fontSize = 15.sp) }
        }
        items(shown, key = { it.id }) { note ->
            NoteRow(note, onClick = { onOpen(note) })
            HorizontalDivider(color = NotesColors.line)
        }
    }
}

@Composable
private fun SyncLine(all: List<Note>, onSettings: () -> Unit) {
    val context = LocalContext.current
    val last by SyncStatus.last.collectAsState()
    val waiting = NoteLogic.waiting(all)
    val refused = all.firstOrNull { !it.synced && it.syncError != null }
    val spaced = Modifier.padding(bottom = 10.dp)
    when {
        Config.load(context) == null -> Row(spaced, verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Not set up yet: notes stay on this phone until Settings has the notes address.",
                color = NotesColors.warn, fontSize = 13.sp, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onSettings) { Text("Set up", maxLines = 1) }
        }
        refused != null -> Row(spaced, verticalAlignment = Alignment.CenterVertically) {
            Text("Not synced: ${refused.syncError}", color = NotesColors.fail, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                Notes.clearErrors(context)
                SyncWorker.enqueue(context)
            }) { Text("Retry", maxLines = 1) }
        }
        waiting > 0 -> {
            val count = if (waiting == 1) "1 change waiting to sync" else "$waiting changes waiting to sync"
            val why = last?.let { t -> t.problem?.let { "$it (last try ${shortTime(context, t.at)})" } }
            Text(if (why == null) count else "$count. $why", color = NotesColors.dim, fontSize = 13.sp, modifier = spaced)
        }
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
            Text(time, color = NotesColors.dim, fontSize = 12.sp, maxLines = 1)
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
    val all by Notes.items.collectAsState()
    val unsaved by Notes.unsaved.collectAsState()
    val stored = all.firstOrNull { it.id == noteId && !it.deleted }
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
    // Leaving the app with the note open (Home, the power button) saves and syncs it too.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { save(sync = true) }
    BackHandler {
        if (confirmDelete) {
            confirmDelete = false
        } else {
            save(sync = true)
            onDone()
        }
    }

    Column(Modifier.page(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                save(sync = true)
                onDone()
            }) { Text("Done", color = NotesColors.accent, fontSize = 16.sp, maxLines = 1) }
            Spacer(Modifier.weight(1f))
            if (stored != null) {
                TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = NotesColors.fail, maxLines = 1) }
            }
        }
        if (confirmDelete) {
            Confirm(
                question = "Delete this note? It goes from this phone and from your PC.",
                yes = "Delete",
                onYes = {
                    gone = true
                    Notes.delete(context, noteId)
                    SyncWorker.enqueue(context)
                    onDone()
                },
                onNo = { confirmDelete = false },
            )
        }
        // Kept in memory meanwhile, and saved by the next save that finds room.
        if (unsaved) {
            Text("Phone storage is full: this note is not saved on the phone yet. Free some space.", color = NotesColors.fail, fontSize = 13.sp)
        }
        // The text box scrolls inside itself and shrinks above the keyboard.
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

/** Asks before anything that cannot be undone. */
@Composable
private fun Confirm(question: String, yes: String, onYes: () -> Unit, onNo: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(question, color = NotesColors.warn, fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onNo, modifier = Modifier.weight(1f)) { Text("Keep", maxLines = 1) }
            Button(
                onClick = onYes,
                colors = ButtonDefaults.buttonColors(containerColor = NotesColors.fail),
                modifier = Modifier.weight(1f),
            ) { Text(yes, maxLines = 1) }
        }
    }
}

// ---------------------------------------------------------------------- recording

private const val READY = "ready"
private const val RECORDING = "recording"
private const val DONE = "done"

/**
 * A recording is never lost by accident: Back stops it and keeps it, Discard asks first, and
 * leaving the app (Home, the power button, a call) stops it and saves it as a note. The screen
 * stays on while recording.
 */
@Composable
private fun RecordScreen(onDone: () -> Unit, onKeptInBackground: (String) -> Unit) {
    val context = LocalContext.current
    val recorder = remember { Recorder(context) }
    val id = rememberSaveable { Notes.newId() }
    var phase by rememberSaveable { mutableStateOf(READY) }
    var durationMs by rememberSaveable { mutableStateOf(0L) }
    var caption by rememberSaveable { mutableStateOf("") }
    var kept by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var elapsed by remember { mutableLongStateOf(0L) }
    var confirmDiscard by remember { mutableStateOf(false) }

    /** Stops and keeps what is long enough. [why]: Android stopped it (an error), said instead of "too short". */
    fun stop(why: String? = null) {
        val length = recorder.stop()
        if (length == null || length < 700) {
            // Nothing worth keeping, so no file is left behind either.
            Notes.audioFile(context, id).delete()
            message = why ?: "That was too short to keep. Try again."
            phase = READY
        } else {
            durationMs = length
            phase = DONE
            if (why != null) message = "$why What was recorded is kept."
        }
    }

    fun start() {
        message = ""
        val file = Notes.audioFile(context, id)
        // A full phone would end the recording half-way, so it is refused before it starts.
        if (!Recorder.hasRoom(file)) {
            message = "The phone is almost full (under ${Recorder.MIN_FREE_BYTES / (1024 * 1024)} MB free). Free some space, then record."
            return
        }
        val started = recorder.start(
            file,
            onLimit = { stop() },
            onError = { if (phase == RECORDING) stop("The recording stopped: the phone could not carry on (storage full, or the microphone was needed elsewhere).") },
        )
        if (started) {
            phase = RECORDING
            if (inCall(context)) message = "A call is on: the recording may stay silent until it ends."
        } else {
            message = "Could not use the microphone. Another app may be using it."
        }
    }

    fun keep(): Boolean {
        if (kept) return false
        Notes.addVoice(context, id, durationMs, caption.trim())
        // Only once the note exists: if adding it failed, the next way out tries again.
        kept = true
        SyncWorker.enqueue(context)
        return true
    }

    fun discard() {
        recorder.cancel()
        Notes.audioFile(context, id).delete()
        onDone()
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            start()
        } else {
            message = "The microphone is not allowed. On a phone locked by Keeper: Admin > Allow permission prompts, then try again."
        }
    }

    // Android closed the app mid-recording: the half-made file cannot be played.
    LaunchedEffect(Unit) {
        if (phase == RECORDING && !recorder.recording) {
            Notes.audioFile(context, id).delete()
            phase = READY
            message = "The recording was interrupted. Try again."
        }
    }
    LaunchedEffect(phase) {
        while (phase == RECORDING) {
            elapsed = recorder.elapsedMs
            delay(250)
        }
    }
    val view = LocalView.current
    DisposableEffect(phase) {
        view.keepScreenOn = phase == RECORDING
        onDispose { view.keepScreenOn = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (phase == RECORDING) stop()
        if (phase == DONE && keep()) onKeptInBackground(id)
    }
    DisposableEffect(Unit) {
        onDispose {
            // Never left running or half-made: a recording still going is stopped and kept.
            if (recorder.recording) {
                val length = recorder.stop()
                if (length != null && length >= 700 && !kept) {
                    durationMs = length
                    keep()
                } else if (!kept) {
                    // Too short to keep: no file is left behind.
                    Notes.audioFile(context, id).delete()
                }
            }
        }
    }
    BackHandler {
        when {
            confirmDiscard -> confirmDiscard = false
            phase == RECORDING -> stop()
            phase == DONE -> {
                // Going back after recording keeps it: a note is easy to delete and hard to say again.
                keep()
                onDone()
            }
            else -> onDone()
        }
    }

    Column(
        Modifier.page().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            when (phase) {
                READY -> TextButton(onClick = onDone) { Text("Cancel", color = NotesColors.dim, maxLines = 1) }
                DONE -> TextButton(onClick = { confirmDiscard = true }) { Text("Discard", color = NotesColors.dim, maxLines = 1) }
                // While recording, Stop (or Back) is the way out, and it keeps the recording.
                else -> Unit
            }
        }
        if (confirmDiscard) {
            Confirm(
                question = "Discard this recording? It cannot be brought back.",
                yes = "Discard",
                onYes = { discard() },
                onNo = { confirmDiscard = false },
            )
        }
        Text(
            when (phase) {
                RECORDING -> NoteLogic.duration(elapsed)
                DONE -> NoteLogic.duration(durationMs)
                else -> "Voice note"
            },
            color = NotesColors.ink, fontSize = 40.sp, fontWeight = FontWeight.Light, maxLines = 1,
        )
        when (phase) {
            READY -> {
                RoundButton("Record", NotesColors.fail) {
                    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                    else askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
                Text("Up to ${Recorder.MAX_MS / 60000} minutes.", color = NotesColors.dim, fontSize = 13.sp)
            }
            RECORDING -> {
                RoundButton("Stop", NotesColors.ink) { stop() }
                Text("Stops by itself at ${Recorder.MAX_MS / 60000} minutes.", color = NotesColors.dim, fontSize = 13.sp)
            }
            else -> {
                PlayControls(Notes.audioFile(context, id), durationMs)
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it.take(NoteLogic.MAX_TEXT) },
                    label = { Text("Caption (optional)") },
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                )
                Button(
                    onClick = {
                        keep()
                        onDone()
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Save", fontSize = 17.sp, maxLines = 1) }
            }
        }
        if (message.isNotEmpty()) Text(message, color = NotesColors.warn, fontSize = 14.sp)
    }
}

/** Round at normal text sizes; grows into a pill with a large font rather than breaking the word. */
@Composable
private fun RoundButton(text: String, color: Color, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(containerColor = color),
        modifier = Modifier.sizeIn(minWidth = 132.dp, minHeight = 132.dp),
    ) { Text(text, fontSize = 18.sp, color = NotesColors.night, maxLines = 1, softWrap = false) }
}

/**
 * Play, pause and carry on, with how far it has got. Playback stops when the app is left, and
 * the screen stays on while it plays.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayControls(file: File, durationMs: Long) {
    val player = remember { Player() }
    var state by remember { mutableStateOf("stopped") } // stopped, playing, paused
    var position by remember { mutableLongStateOf(0L) }
    var failed by remember { mutableStateOf(false) }

    fun ended() {
        state = "stopped"
        position = 0
    }

    LaunchedEffect(state) {
        while (state == "playing") {
            position = player.positionMs
            delay(250)
        }
    }
    val view = LocalView.current
    DisposableEffect(state) {
        view.keepScreenOn = state == "playing"
        onDispose { view.keepScreenOn = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        player.stop()
        ended()
    }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    val available = file.exists()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                failed = false
                when (state) {
                    "playing" -> {
                        player.pause()
                        state = "paused"
                    }
                    "paused" -> state = if (player.resume()) "playing" else "stopped"
                    else -> if (player.play(file) { ended() }) state = "playing" else failed = true
                }
            },
            enabled = available,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 52.dp),
        ) { Text(if (state == "playing") "Pause" else "Play", fontSize = 17.sp, maxLines = 1) }
        if (state == "paused") {
            OutlinedButton(
                onClick = {
                    player.stop()
                    ended()
                },
                modifier = Modifier.heightIn(min = 52.dp),
            ) { Text("From the start", color = NotesColors.ink, maxLines = 1) }
        }
        Text(
            if (state == "stopped") NoteLogic.duration(durationMs) else NoteLogic.duration(position) + " / " + NoteLogic.duration(durationMs),
            color = NotesColors.ink, fontSize = 20.sp, maxLines = 1,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
    }
    if (failed) Text("This recording cannot be played.", color = NotesColors.warn, fontSize = 13.sp)
}

// ---------------------------------------------------------------------- a voice note

@Composable
private fun VoiceScreen(id: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val all by Notes.items.collectAsState()
    val note = all.firstOrNull { it.id == id && !it.deleted }
    var caption by rememberSaveable { mutableStateOf(note?.text ?: "") }
    var confirmDelete by remember { mutableStateOf(false) }
    var gone by remember { mutableStateOf(false) }

    fun save() {
        if (gone) return
        val current = Notes.get(context, id)?.takeIf { !it.deleted } ?: return
        if (caption.trimEnd() != current.text) {
            Notes.updateText(context, id, caption.trimEnd())
            SyncWorker.enqueue(context)
        }
    }
    DisposableEffect(Unit) { onDispose { save() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { save() }
    BackHandler {
        if (confirmDelete) {
            confirmDelete = false
        } else {
            save()
            onDone()
        }
    }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                save()
                onDone()
            }) { Text("Done", color = NotesColors.accent, fontSize = 16.sp, maxLines = 1) }
            Spacer(Modifier.weight(1f))
            if (note != null) TextButton(onClick = { confirmDelete = true }) { Text("Delete", color = NotesColors.fail, maxLines = 1) }
        }
        if (note == null) {
            Text("This note is no longer on the phone.", color = NotesColors.dim)
            return@Column
        }
        if (confirmDelete) {
            Confirm(
                question = "Delete this note? It goes from this phone and from your PC.",
                yes = "Delete",
                onYes = {
                    gone = true
                    Notes.delete(context, id)
                    SyncWorker.enqueue(context)
                    onDone()
                },
                onNo = { confirmDelete = false },
            )
        }
        Text(fullTime(context, note.createdAt), color = NotesColors.dim, fontSize = 13.sp)
        val file = Notes.audioFile(context, id)
        PlayControls(file, note.durationMs)
        if (!file.exists()) Text("The recording is not on this phone. Settings > Restore brings it back.", color = NotesColors.warn, fontSize = 13.sp)
        OutlinedTextField(
            value = caption,
            onValueChange = { caption = it.take(NoteLogic.MAX_TEXT) },
            label = { Text("Caption") },
            maxLines = 8,
            modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
        )
    }
}

// ---------------------------------------------------------------------- settings

@Composable
private fun SettingsScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val stored = remember { Config.stored(context) }
    var url by rememberSaveable { mutableStateOf(stored?.url ?: "") }
    var token by rememberSaveable { mutableStateOf(stored?.token ?: "") }
    var message by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    val restoring by Restore.running.collectAsState()
    val restoreStatus by Restore.status.collectAsState()
    val scope = rememberCoroutineScope()

    // Notes work without settings, so this screen can always be left.
    BackHandler { onDone() }

    /** Saves what is typed; null (with the reason shown) when it cannot be used. */
    fun saveTyped(): NotesConfig? {
        val problem = Config.problemWith(url, token)
        if (problem != null) {
            message = problem
            return null
        }
        // A different notes service has none of the notes yet: every note goes to it again.
        if (Config.save(context, url, token)) Notes.forNewServer(context)
        Notes.clearErrors(context)
        SyncWorker.enqueue(context)
        return Config.load(context)
    }

    Column(Modifier.page().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onDone) { Text("Back", color = NotesColors.dim, fontSize = 16.sp, maxLines = 1) }
        Text("Notes settings", color = NotesColors.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Notes are kept on this phone and copied to your own notes service, where Calm Inbox on the PC shows them. " +
                "The address and phone token come from its setup; they can also be sent over USB (see the README).",
            color = NotesColors.dim,
            fontSize = 14.sp,
        )
        if (Config.load(context) == null) {
            Text("Until then, notes stay on this phone. Nothing is lost.", color = NotesColors.dim, fontSize = 14.sp)
        }
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.trim() },
            label = { Text("Notes address") },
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
            keyboardActions = KeyboardActions(onDone = { if (saveTyped() != null) onDone() }),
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
                    checking = true
                    message = "Checking..."
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { NotesClient(NotesConfig(Config.normalize(url), token)).check() }
                        checking = false
                        message = result ?: "The notes service answered. Syncing will confirm the token."
                    }
                },
                enabled = !checking,
                modifier = Modifier.weight(1f),
            ) { Text("Check", maxLines = 1) }
            Button(
                onClick = { if (saveTyped() != null) onDone() },
                modifier = Modifier.weight(1f),
            ) { Text("Save", maxLines = 1) }
        }
        HorizontalDivider(color = NotesColors.line)
        Text(
            "A new or reset phone: enter the address and token, then bring your notes back from the notes service. " +
                "Notes already here are kept.",
            color = NotesColors.dim,
            fontSize = 14.sp,
        )
        OutlinedButton(
            onClick = {
                val config = saveTyped() ?: return@OutlinedButton
                message = ""
                Restore.start(context, config)
            },
            enabled = !restoring,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (restoring) "Restoring..." else "Restore notes", maxLines = 1) }
        if (restoreStatus.isNotEmpty()) Text(restoreStatus, color = NotesColors.warn, fontSize = 14.sp)
    }
}

/**
 * Restore runs apart from the screen: leaving Settings neither stops it nor lets a second one
 * start, and coming back shows how it went.
 */
private object Restore {
    val running = MutableStateFlow(false)
    val status = MutableStateFlow("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, config: NotesConfig) {
        if (!running.compareAndSet(false, true)) return
        status.value = "Restoring..."
        val app = context.applicationContext
        scope.launch {
            try {
                status.value = restore(app, config)
            } finally {
                running.value = false
            }
        }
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
                // What the phone has now: a note deleted here and not yet synced stays gone, recording too.
                val local = Notes.get(context, n.id)?.takeIf { !it.deleted } ?: continue
                notes++
                val file = Notes.audioFile(context, n.id)
                if (local.kind == NoteKind.VOICE && !file.exists()) {
                    when {
                        !client.downloadAudio(n.id, file) -> missing++
                        // Deleted while it downloaded: no recording is left behind.
                        Notes.get(context, n.id)?.deleted != false -> file.delete()
                    }
                }
            }
            if (!page.more) break
            after = page.cursor
        }
        // The synced notes are back: the damaged-file notice has done its job.
        Notes.dismissDamaged(context)
        when {
            notes == 0 -> "Nothing to restore: the notes service has no notes."
            missing > 0 -> "Restored $notes notes. $missing recordings could not be downloaded; try again later."
            else -> "Restored $notes notes."
        }
    } catch (e: IOException) {
        NotesClient.addressProblem(e) ?: "Could not reach the notes service. Try again with signal."
    } catch (e: Exception) {
        "The notes service sent something unexpected. Check the address and token."
    }
}

/** A phone or video call holds the microphone. Told by the audio mode, so no phone permission is needed. */
private fun inCall(context: Context): Boolean {
    val mode = context.getSystemService(AudioManager::class.java)?.mode
    return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
}

private fun shortTime(context: Context, ms: Long): String =
    if (DateUtils.isToday(ms)) DateFormat.getTimeFormat(context).format(Date(ms))
    else DateFormat.getMediumDateFormat(context).format(Date(ms))

private fun fullTime(context: Context, ms: Long): String =
    DateFormat.getMediumDateFormat(context).format(Date(ms)) + ", " + DateFormat.getTimeFormat(context).format(Date(ms))

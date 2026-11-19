# Notes (phone app)

Android app `com.rajadi.lockdown.notes`. Keeper's policy already lists this package as one of the
two apps allowed online, and gives it the microphone.

- **Write:** the first line is the title. Saved on the phone as you type, synced when you leave
  the note.
- **Record:** a voice note up to 10 minutes, with an optional caption. Play it back before saving.
- **Search** every note, newest change first. A small amber dot marks a change not yet synced; red
  means the service refused it (the reason is shown, with Retry).
- **Edit and delete** on the phone; the PC follows at the next sync.
- **Restore** (Settings): a new or reset phone gets every note and recording back from the service.

How it behaves:
- **Works before it is set up.** It opens on the list even with no notes address; notes stay on the
  phone until Settings has one. Every screen has Back, and every screen scrolls, so nothing is out
  of reach with a large font, the phone turned, or the keyboard open.
- **A recording is never lost by accident.** Back stops it and keeps it; Discard asks first; leaving
  the app (Home, the power button, a call) stops it and saves it as a note. The screen stays on
  while recording. Voice notes play, pause and carry on.
- **A recording cannot fill the phone.** It does not start with under 10 MB free, and stops by
  itself at 10 minutes or 12 MB. If Android cannot carry on (storage full, the microphone taken)
  it stops, keeps what was recorded and says so. During a call it warns that the recording may be
  silent. A take too short to keep leaves no file behind.
- **Says why it is waiting.** "2 changes waiting to sync. Waiting for signal (last try 4:10 PM)". A
  name that cannot be found, a certificate that does not fit or blocked plain http:// says "Check
  the address in Settings" instead. Debug builds accept http:// only for the test server on the PC
  (10.0.2.2, 127.0.0.1, localhost), and Settings refuses a token with spaces or odd characters.
- **Nothing is lost.** Everything is saved on the phone first, then synced in order. The notes file
  is flushed to the disk and replaced in one step, so a power cut leaves the old notes or the new,
  never half a file. A file that cannot be read is put aside, never written over, and the list says
  so (Restore brings the synced notes back). A full phone keeps the change in memory, says "Phone
  storage is full", and saves it with the next change.
- **Retries.** No signal, a timeout or a busy service means it waits and tries again (30 s, then
  longer each time), including after a restart. A note that has to wait (say, a recording that
  will not upload) is skipped for that run, so the notes behind it still go; three in a row that
  cannot reach the service end the run. A long backlog carries on in a new run at once. A new
  change starts a fresh try at once and stops the run still going.
- **Deleting** a note that was ever handed to the service, answered or not, deletes it there too,
  recording included; one that never left the phone just goes.
- **Versions:** each change gets a higher version number and the service keeps the highest, so
  retries and late arrivals never undo an edit. If the service already has a newer version than
  the one sent, the latest change wins: a newer edit on the phone goes above it and is sent again,
  otherwise the phone takes the service's copy. A refusal stays with the version it was for, not
  a newer edit.
- **A new notes address** gets every note again, recordings included.
- **Recordings** go straight to your private storage through a link that works for 15 minutes,
  then the note follows. When storage refuses the link three times in a row, or the service has
  the note as deleted, the note shows as refused, with Retry.
- **No Google services:** plain HTTPS, so it works through Keeper's firewall.

## Build and test

```
gradlew.bat testDebugUnitTest assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Unit tests cover titles and previews,
search, the order notes sync in (and skipping one that has to wait), durations, restore never
overwriting a change not yet sent, which deletes must reach the service, refusals kept to their
version, two notes with one id, a new address, a newer copy on the service, and which addresses and
tokens Settings accepts.

For the real phone use `gradlew.bat assembleRelease` (`app/build/outputs/apk/release/app-release.apk`):
optimized by R8 and several times faster on screen. It is signed with this PC's key, like the debug
build, so it installs over it in place. It talks HTTPS only, so it cannot reach the local test server.

No motion: no ripples, no scroll stretch, no screen-open animation; "Checking..." and similar are
plain text.

## Install on a phone locked by Keeper

1. Keeper: long-press the clock, Admin, switch on **Allow app installs** (it closes by itself).
2. `adb install -r app-debug.apk`
3. Keeper puts Notes on the home screen, lets it online, and gives it the microphone.
4. Send the address and phone token:
   ```
   powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws -Token <phone token>
   ```
   Or type them in the app's Settings. For the local test server from the emulator, use
   `-Url http://10.0.2.2:8790` (debug builds only; release builds accept HTTPS only).

Tested 17 Nov 2026 on the locked Android 16 emulator against the local service:
- **Keeper:** listed Notes as an internet app and gave it the microphone.
- **Text notes:** written, edited, renamed and deleted.
- **Voice notes:** two recorded with captions and uploaded; one played to the end in Calm Inbox;
  one deleted, and its recording went with it.

## Files

```
data/Config.kt         notes address and token
data/NoteLogic.kt      the note, titles, search, what to sync next, restore rules (unit tested)
data/Notes.kt          every note on the phone, written before syncing; recordings in audio/
net/NotesClient.kt     talks to the notes service and uploads recordings
work/SyncWorker.kt     syncs in the background, retries when offline
audio/Recorder.kt      records voice notes (AAC, .m4a)
audio/Player.kt        plays them from the phone's own copy
ConfigReceiver.kt      setup from the PC over USB (only adb can send it)
ui/MainActivity.kt     list and search, writing, recording, a voice note, settings and restore
```

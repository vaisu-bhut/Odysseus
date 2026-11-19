# Notifications (phone app)

Android app `com.rajadi.lockdown.notify`, the calm phone's one window to the outside. Keeper's
policy already lists this package as one of the two apps allowed online.

Two tabs:

- **Inbox:** messages from Gmail and Slack (filled by `messages\`). Right-away ones (people on your
  list, direct messages, mentions, urgent words) notify at once; the rest are gathered into one
  quiet notification at 12:00 and 18:00. Open a message to read it in full and reply; the reply
  shows "Sent on Slack" (or Gmail) once it has gone out.
- **To your PC:** write a note, and Calm Inbox shows it on the PC.

How it behaves:

- **Nothing is lost.** Notes and replies are saved on the phone first, then sent in order. No
  signal, a timeout or a busy server means it waits and tries again (30 s, then longer each time),
  including after a restart. Writing something new starts a fresh try at once, and so do opening
  the app (at most once a minute) and a check that gets through, so it never waits hours behind an
  old retry delay. The inbox ignores repeats, so a retry never shows up twice.
- **Saved safely.** Each save reaches the phone's storage before it replaces the last one, and the
  version before is kept as a backup. If neither can be read, the app says "Saved notes could not
  be read" and keeps the damaged file, instead of quietly starting empty.
- **Checks every 15 minutes** (Android's minimum for background work) and whenever the app is
  opened. The first check after setup is silent, so a month of old messages does not ring at once;
  it stays silent until a check has read the whole inbox. A busy inbox (timeout, too many requests,
  server error) is tried again, not taken as a refusal.
- **At most 3 notifications at a time:** the newest unread right-away messages, then one "more
  messages" summary for the rest. Reading a message, or opening the app on the Inbox, takes them
  away; one swiped away does not come back.
- **The 12:00 and 18:00 digest** counts every unread message still waiting, not only the new ones,
  and comes on time without signal (it only needs what is already on the phone).
- **Notifications off shows.** The Inbox tab says "Notifications are off", with Turn on, and nothing
  counts as announced until they are back on.
- **Reply results** are looked up 2.5 minutes after a reply goes out and at each check, starting
  from the oldest reply still waiting. After the inbox's 30 days a reply says no result came back.
- **A new inbox address starts over:** the old messages and reading position go, the first check
  is silent again, and replies still waiting say the address changed.
- **Refused notes or replies** (wrong token, for example) are set aside with the reason and a
  Retry button, so they do not hold up the rest.
- **A wrong token shows.** Settings > Check tests the token, not just the address, and if a check
  fails the Inbox tab says so ("Last check 4:14 PM: the inbox did not accept the token") with
  Check now, instead of staying quietly empty.
- **Works before it is set up**, with Back on every screen: notes to the PC wait on the phone until
  the inbox address is in Settings. Half-written notes and replies survive switching tabs, opening
  Settings, turning the phone and tapping a notification. Every screen scrolls, and with a large
  font the tabs wrap instead of squeezing Settings.
- **No Google services:** plain HTTPS, so it works through Keeper's firewall.
- **Setup over USB:** the address and token can be sent from the PC, so the long token is never
  typed on the phone. An open app shows the new setup at once.

## Build and test

Open this folder in Android Studio, or:

```
gradlew.bat testDebugUnitTest assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Unit tests cover when the digest is due
(including midnight and the day the clocks change), which notifications are up, the silent first
check and the digest count, sending passes that were replaced, and finding reply results.

For the real phone use `gradlew.bat assembleRelease` (`app/build/outputs/apk/release/app-release.apk`):
optimized by R8 and several times faster on screen. It is signed with this PC's key, like the debug
build, so it installs over it in place. It talks HTTPS only, so it cannot reach the local test server.

No motion: no ripples, no scroll stretch, no screen-open animation; anything that takes a moment
says so in plain text.

## Install on a phone locked by Keeper

Samsung phones: before Keeper locks the phone, turn off Settings > Battery > Background usage
limits > **Put unused apps to sleep** (on some versions under Battery and device care). Otherwise
Samsung can put Notifications to sleep after a few days, and messages stop coming in.

1. Keeper: long-press the clock, Admin, switch on **Allow app installs**.
2. `adb install -r app-debug.apk`
3. Switch **Allow app installs** off again. Keeper puts Notifications on the home screen, marked
   online, and allows its notifications.
4. Send the address and phone token, and keep the app out of deep sleep:
   ```
   powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws
   ```
   It asks for the phone token (hidden while you paste it, so it stays out of PowerShell's
   history), then puts the app on Android's battery allowlist
   (`adb shell dumpsys deviceidle whitelist +com.rajadi.lockdown.notify`). That keeps right-away
   messages on time in deep sleep (Doze), when Android otherwise runs the 15-minute check only
   every few hours; the app cannot do this for itself on a locked phone. The address and token can
   also be typed in the app's Settings, but the allowlist needs the script or that adb line.

For the local test server from the emulator, use `-Url http://10.0.2.2:8787` (debug builds only;
release builds accept HTTPS only).

## Files

```
data/Config.kt         inbox address and token
data/Outbox.kt         notes and replies on the phone, written before sending
data/Incoming.kt       the phone's copy of its inbox, what was seen and notified
data/SafeFile.kt       saving so a crash or a full phone never leaves a file half-written
net/InboxClient.kt     talks to the inbox
work/SendWorker.kt     sends notes and replies in the background, retries when offline
work/FetchWorker.kt    checks for new messages and reply results every 15 minutes
work/DigestWorker.kt   the 12:00 / 18:00 digest on time, without signal
Notifier.kt            notifications, rebuilt from the stored messages after every change
DigestClock.kt         when the digest is due
ConfigReceiver.kt      setup from the PC over USB (only adb can send it)
ui/MainActivity.kt     inbox, message and reply, notes to the PC, settings
```

# Notifications (phone app)

Android app `com.rajadi.lockdown.notify`: write a message, it goes to the inbox, and Calm Inbox
shows it on the PC. Keeper's policy already lists this package as one of the two apps allowed
online.

- **Nothing is lost.** Each message is saved on the phone first, then sent in order. No signal,
  a timeout or a busy server means it waits and tries again (30 s, then longer each time),
  including after a restart. The inbox ignores repeats, so a retry never shows up twice.
- **Refused messages** (wrong token, for example) are set aside with the reason and a Retry
  button, so they do not hold up the rest.
- **No Google services:** plain HTTPS, so it works through Keeper's firewall.
- **Setup over USB:** the address and token can be sent from the PC, so the long token is never
  typed on the phone.

## Build

Open this folder in Android Studio, or:

```
gradlew.bat assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`.

## Install on a phone locked by Keeper

1. Keeper: long-press the clock, Admin, switch on **Allow app installs**.
2. `adb install app-debug.apk`
3. Switch **Allow app installs** off again. Keeper puts Notifications on the home screen, marked online.
4. Send the address and phone token:
   ```
   powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws -Token <phone token>
   ```
   Or type them in the app's Settings.

For the local test server from the emulator, use `-Url http://10.0.2.2:8787` (debug builds only;
release builds accept HTTPS only).

## Files

```
data/Config.kt         inbox address and token
data/Outbox.kt         messages on the phone, written before sending
net/InboxClient.kt     talks to the inbox
work/SendWorker.kt     sends the outbox in the background, retries when offline
ConfigReceiver.kt      setup from the PC over USB (only adb can send it)
ui/MainActivity.kt     write, sent list, settings
```

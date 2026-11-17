# Lockdown phone: Keeper

Keeper turns an Android phone into a calm, single-purpose phone. It keeps a short list of apps,
hides everything else, and lets exactly two apps reach the internet. It needs no root and no custom
OS. It uses Android's built-in "device owner" mode, the same mode companies use for managed phones.

- Test phone: Samsung Galaxy F22, Android 13, One UI 5.1
- Real phone: Samsung Galaxy S23 FE, Android 16, One UI 8.5
- Built for Android 16 (`targetSdk 36`), runs on Android 13 and newer (`minSdk 33`)
- Works on any phone brand: apps are found by Samsung, Google and plain Android names first, then by
  Android's standard lookups (default dialer, default SMS app, calculator, camera, and so on)

## What the phone has once locked

| App | Internet | Gets |
|---|---|---|
| Phone, Messages (SMS), Contacts | No | Calls and texts use the cell network |
| Clock, Calculator | No | Nothing extra |
| Google Maps (offline areas) | No | Location (GPS) |
| Music | No | Audio files |
| Camera | No | Camera only, no microphone, no location. No gallery app |
| My Files | No | Music, map data, photos, recordings |
| Notifications ([../notifications](../notifications/README.md)) | **Yes** | Notifications |
| Notes ([../notes](../notes/README.md)) | **Yes** | Microphone for voice notes |
| Keeper Settings | No | Volume, brightness, screen timeout |

Everything else is hidden, has no internet, and has no camera, microphone, location or other sensors.
Assistants and AI (Google app, Gemini, Bixby, Circle to Search, Galaxy AI services), payments,
stores, browsers, Gallery, Quick Share, Secure Folder, DeX and Modes & Routines are hidden.

Radios and the cable (each can be changed in `policy.json`):

| | Locked phone | Opened from Admin (PIN), closes by itself |
|---|---|---|
| Wi-Fi | On, saved networks only. Only the two internet apps get through, on any network | **Join a Wi-Fi network** (10 min): Wi-Fi settings, and a cafe or hotel sign-in page |
| Bluetooth | On, for the safe list only. Anything else that connects or pairs switches Bluetooth off, and Admin shows which device it was | **Pair a Bluetooth device** (10 min): what is paired when it closes becomes the safe list |
| USB | Charging and USB-C headphones. No file transfer, no USB drives or memory cards | **USB file transfer** (15 min) |
| NFC | On; payment apps stay hidden | |
| Hotspot, tethering | Off | |

`"wifi": false` and `"bluetooth": false` turn them off and lock them off instead. More on what can
and cannot get in: [../docs/s23-fe-risks-and-security.md](../docs/s23-fe-risks-and-security.md).

## How it stays locked

The rule is **default deny**. Keeper lists what is allowed, never what is blocked, so features that
arrive in future Android versions are blocked without changes.

1. **Hiding.** Any package with an app icon or a home screen that is not on the list gets hidden,
   along with the names under `alwaysHide`. Keeper re-checks after every boot, after any app install
   or update, and on its home screen every six hours.
2. **Kiosk mode (lock task).** Only the allowed apps can open at all, and an allowed app cannot pull
   another app's screen into its own window either (for example a Settings page from inside Maps).
   The quick settings panel is disabled. Android's Settings app cannot be opened. A short list of
   system screens may still appear: permission prompts, the in-call screen, the "open with" chooser,
   file and ringtone pickers, emergency alerts and Samsung SOS.
3. **Firewall.** Keeper runs an always-on VPN in lockdown mode that drops every packet. The two
   internet apps are routed around it. If the firewall stops, lockdown mode blocks everything else.
4. **Permissions.** New permission requests are denied automatically. Each allowed app gets only the
   permissions listed for it. Every other app and service loses camera, microphone, location and the
   other sensors, except for the few system parts that emergency calls and Maps' GPS depend on.
5. **Restrictions.** No installs, no uninstalls, no new accounts or users, no VPN or Private DNS
   changes, no date changes, no assistant screen reading, no autofill, no overlays, no file
   transfer over USB, and more. Out of debug mode: no USB debugging, no factory reset from Settings,
   no safe mode.
6. **Admin windows.** Every Admin switch (installs, Maps online, permission prompts, USB debugging,
   USB file transfer, joining Wi-Fi, pairing Bluetooth) opens one thing for a set number of minutes
   (`maintenance.minutes` in `policy.json`) and closes by itself: an exact alarm re-applies the
   policy on the minute, and so does the home screen if it shows after the time is up. Android
   Settings can open only inside the windows that need it.

Every pass writes a report: what was applied, what this Android version does not support, and what
failed. Open it from Admin.

## Project layout

```
app/src/main/assets/policy.json      the whole policy: apps, permissions, radios, restrictions
app/src/main/java/com/rajadi/lockdown/
  enforce/Enforcer.kt                applies the policy through DevicePolicyManager
  firewall/FirewallVpnService.kt     the drop-everything VPN
  ui/HomeActivity.kt                 home screen, first-run review, "Lock this phone"
  ui/AdminActivity.kt                PIN-protected switches and the last report
  ui/SettingsActivity.kt             volume, brightness, screen timeout
  Keeper.kt, KeeperApp.kt            background work, package watcher
  state/PermissionLedger.kt          remembers permissions taken, so removal gives them back
  receivers/BootReceiver.kt          re-applies after restart and after Keeper is updated
  receivers/DebugRemoveReceiver.kt   adb-only removal while debugMode is on
tools/verify-lockdown.ps1            checks the lockdown on a connected phone or emulator
```

Stack: Kotlin, Jetpack Compose, Gradle (Kotlin DSL). No third-party libraries.

## Build

You need Android Studio (it brings Java and the Android SDK). Open this folder in Android Studio,
let it sync, then **Build > Build APK(s)**. The APK lands in `app/build/outputs/apk/debug/`.

The library versions in `gradle/libs.versions.toml` are checked on the first sync. If Android Studio
offers newer ones, accept them.

**For the real phone, use the release build** (`gradlew.bat assembleRelease`, APK in
`app/build/outputs/apk/release/`). It is optimized and shrunk by R8, and its screens run several
times faster than the debug build's. It is signed with this PC's key
(`%USERPROFILE%\.android\debug.keystore`), the same as the debug build, so either one installs
over the other in place. **Back up that key file:** Keeper can only ever be updated with the key it
was first installed with. The check script needs the debug build (it reads Keeper's report through
`run-as`).

**No motion:** Keeper sets Android's three animation speeds to zero for the whole phone, so every
screen opens and closes at once, in every app; its own screens have no ripples or scroll stretch
either. This needs one permission from the PC (setup step 5). Set `"animations": true` in
`policy.json` to leave the phone's own setting alone.

## Set up the test phone (Galaxy F22)

1. **Back up anything you need, then factory reset** (or remove every account: Google, Samsung).
   Device owner setup refuses to run while any account is signed in or a Secure Folder exists.
2. During setup, connect to Wi-Fi so the network is saved. Skip signing in to Google and Samsung.
3. Install what the phone should keep while installs are still open: Samsung Music if missing,
   and later the Notifications and Notes apps.
4. Turn on USB debugging: Settings > About phone > Software information > tap Build number seven
   times, then Settings > Developer options > USB debugging.
5. From the PC:
   ```
   adb install app-debug.apk
   adb shell dpm set-device-owner com.rajadi.lockdown/.admin.KeeperAdminReceiver
   ```
   **On Android 16 (the S23 FE and the emulator)** that command is refused with "there are already
   some accounts on the device" even when there are none, because setup is already finished. Mark
   setup unfinished for a moment, run it, and mark it finished again. Run all five lines together
   and do not restart the phone in between:
   ```
   adb shell settings put secure user_setup_complete 0
   adb shell settings put global device_provisioned 0
   adb shell dpm set-device-owner com.rajadi.lockdown/.admin.KeeperAdminReceiver
   adb shell settings put secure user_setup_complete 1
   adb shell settings put global device_provisioned 1
   ```
   If the first attempt failed, Keeper is left as a plain admin. Uninstall and reinstall Keeper
   before trying again.

   Then let Keeper switch off animations for the whole phone (a device owner cannot give itself
   this permission):
   ```
   adb shell pm grant com.rajadi.lockdown android.permission.WRITE_SECURE_SETTINGS
   ```
6. If Maps needs a Google account, sign in now. Then download the offline map areas in Maps.
7. Open Keeper. It lists which apps it found. Tap **Lock this phone**.
8. Long-press the clock to open Admin and create the Admin PIN. Read the report.
9. The F22 has no T-Mobile data, so in Admin turn on **Wi-Fi for testing**. Apps stay firewalled.

## Test checklist

First run the automatic checks with the phone connected (debug build of Keeper). They cover icons,
kiosk mode, blocked Settings, links and assistants, firewall, restrictions, radios and permissions:

```
powershell -ExecutionPolicy Bypass -File tools\verify-lockdown.ps1
```

Then check by hand what a script cannot:

- [ ] Home shows only the allowed apps. The app drawer, Play Store and Settings cannot be reached.
- [ ] Pull down the status bar: notifications show, quick settings toggles do not.
- [ ] Calls in and out, SMS in and out, emergency dialer from the lock screen.
- [ ] Maps finds your location with Wi-Fi testing off, and shows offline areas.
- [ ] Camera takes photos. Tapping the thumbnail does nothing (no gallery).
- [ ] My Files opens music and photos.
- [ ] Any non-internet app (for example Maps with Admin's Maps switch off) cannot load anything online.
- [ ] Install the Notifications or Notes app with **Allow app installs** on: it appears, is online,
      and installs are blocked again once the switch is off.
- [ ] Long-press the power button: Bixby or Gemini does not open.
- [ ] Wi-Fi: the saved network connects; a new one can only be added inside **Join a Wi-Fi network**;
      a cafe sign-in page opens during that window.
- [ ] Bluetooth: earbuds paired inside **Pair a Bluetooth device** reconnect after the window closes
      and appear on Admin's safe list. A phone or speaker that is not on the list cannot pair; if it
      does connect, Bluetooth switches off and Admin names it.
- [ ] USB: plugged into a PC, the phone only charges and the PC sees no files. USB-C headphones
      play. Inside **USB file transfer**, the PC can copy music.
- [ ] Each Admin window closes by itself at the time it shows.
- [ ] Restart the phone: everything is still locked.
- [ ] Admin report shows no FAIL lines. WARN lines say what this Android version cannot do.
- [ ] **Remove lockdown** in Admin brings the phone back to normal.

## Tested so far

Android 16 emulator (API 36, Google Play image), 14 Nov 2026. First lock pass: 0 failures.

| Check | Result |
|---|---|
| Home shows only the allowed apps, icons in grey | Pass |
| Android Settings, Chrome, Play Store, YouTube cannot open | Pass |
| Assistant, voice command, web search and web links have nothing to open | Pass |
| Quick settings panel shows notifications only, no toggles | Pass |
| Installing an app from the PC is refused | Pass |
| Maps loads nothing while offline; loads the map once Admin lets it online; offline again after | Pass |
| Maps has location; Camera has camera but no microphone or location; Messages has no location | Pass |
| Wi-Fi and Bluetooth radios off | Pass |
| After a restart: still kiosk mode, firewall on in lockdown, Keeper is home | Pass |
| Remove lockdown: device owner gone, apps back, installs work again | Pass |

15 Nov 2026, final build (NFC on, any-brand lookups, update hook, and fixes from an independent
code review):

| Emulator | `verify-lockdown.ps1` | Also checked |
|---|---|---|
| Android 16 (API 36) | 38 passed, 0 failed | Updating Keeper in place re-applies the policy at once and lifts a restriction the old build had set; GPS delivers fixes |
| Android 13 (API 33, the F22's version) | 37 passed, 0 failed | Plain device-owner command works; restart: boot pass, no crash; adb escape hatch removes the lockdown, leaves kiosk mode, and gives back all 85 sensor permissions the phone had |

Fixed after the review (each confirmed on the emulators where it could be):

- Location was switched off by the `no_share_location` restriction while the report said "On". Removed;
  the report now reads the real location state, and the check script tests it.
- Two roles resolving to the same app (dialer and contacts are one app on some brands) would have
  crashed the home screen. Now the app gets both roles' permissions and one tile.
- The current default SMS app and dialer are picked first; disabled apps are skipped.
- An allowed app could open another app's screen (such as Settings) inside its own window. Blocked.
- Emergency alerts, Samsung SOS, file and ringtone pickers and the "open with" chooser may appear in kiosk mode.
- Remove lockdown now gives back every permission Keeper took, not just unlocks them.
- "Allow USB debugging" now really switches debugging back on; if Android refuses, Settings opens
  while the switch is on so it can be turned on by hand.
- Wi-Fi for testing is ignored once debug mode is off, so it cannot get stuck on.
- Restrictions removed from the policy are lifted on the next pass.
- The home clock refreshes the moment the screen wakes.
- The PIN check no longer freezes the screen.
- A debug-only adb command removes the lockdown if the Admin PIN is forgotten (see Undo).

16 Nov 2026, Wi-Fi saved networks, Bluetooth safe list, USB lock and self-closing Admin windows:

| Emulator | `verify-lockdown.ps1` | Also checked |
|---|---|---|
| Android 16 (API 36) | 48 passed, 0 failed | Installs, Join Wi-Fi and Pair Bluetooth windows each closed on the minute by the exact alarm; Wi-Fi settings, the sign-in page and the firewall opening only inside their window; Settings shut when its window closed; updating from the 15 Nov build dropped the old "installs allowed" switch. **Real Bluetooth test:** the Android 13 emulator tried to pair with this locked one; Keeper caught the connection, switched Bluetooth off and named the device, and **Turn Bluetooth back on** restored it |
| Android 13 (API 33) | 47 passed, 0 failed | Same update path; the adb test command below switched Bluetooth off and Admin named the device |

Fixed after an independent review of these changes:
- Keeper never heard "device connected" or "paired": those come from the Bluetooth app, and its
  receiver did not accept broadcasts from other apps. Now it does (they are protected broadcasts that
  no app can fake); proven by the two-emulator test above.
- Settings opened from Admin ran inside Keeper's own screen stack, so it could outlive its window.
  It now opens on its own and is shut when the window closes.
- After **Turn Bluetooth back on**, an unknown paired device was trusted again. Paired devices are now
  checked the moment Bluetooth comes on.
- The closing pass now locks pairing and shuts Settings and extra internet access first, and takes
  the safe list last.
- Each pass no longer lifts the Wi-Fi and Bluetooth locks for a moment; it touches them only to
  switch a radio on.
- The check script compares paired devices with the safe list, uses the phone's clock, and lets Maps
  through the firewall check only while its window is open.
- Admin keeps showing what **Remove lockdown** did.

To try the safe list without a second Bluetooth device (debug mode only):
```
adb shell am broadcast -a com.rajadi.lockdown.action.TEST_UNKNOWN_BLUETOOTH -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver
```

On Android 13 the report lists five restrictions as not supported (`no_add_private_profile`,
`no_assist_content`, `no_grant_admin`, `disallow_config_default_apps`, `no_ultra_wideband_radio`).
They belong to newer Android versions; the apps they would cover are hidden anyway.

Not covered by the emulator: calls and SMS on a real network, Samsung's own apps and AI features,
NFC hardware, eSIM, battery behaviour. Those need the F22 and then the S23 FE.

## Moving to the Galaxy S23 FE

1. Test on the Android 16 emulator in Android Studio first, for the parts the F22 cannot show.
2. On the S23 FE: sign out of every account, delete Secure Folder, and turn off Auto Blocker
   (Settings > Security and privacy > Auto Blocker), which can block USB commands. No reset needed.
3. Same steps as the F22 from step 3. Check the S23 FE-only items: NFC on, Samsung Wallet hidden,
   Circle to Search and Gemini blocked, DeX blocked, eSIM data working.
4. When everything passes, set `"debugMode": false` in `policy.json`, rebuild, and update Keeper
   (Admin > Allow app installs, `adb install -r`, switch off again). Keeper re-applies itself
   right after the update.
5. To update Keeper later, with debug mode off: Admin > **Allow USB debugging** and **Allow app
   installs**, `adb install -r`, then switch both off. If the report says USB debugging is still
   off, Android Settings is open while that switch is on: turn on USB debugging in Developer options.

## Undo

- While `debugMode` is true: Admin > **Remove lockdown**. Nothing on the phone is deleted, and
  every permission Keeper took is given back.
- Forgot the Admin PIN while `debugMode` is true: from the PC (only adb can send this; apps cannot)
  ```
  adb shell am broadcast -a com.rajadi.lockdown.action.REMOVE_LOCKDOWN -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver
  ```
- With debug mode off, the lock holds against the person holding the phone. The only way out is a
  full wipe from the recovery menu (power + volume keys), which erases the phone.

## Changing what is allowed

Edit `app/src/main/assets/policy.json` and rebuild. Each app role lists package names in order of
preference: Samsung first, then Google and plain Android names. If none is installed, the `find`
fallbacks look the app up the standard Android way (`default:dialer`, `default:sms`,
`category:...`, `action:...`), accepting only apps that came with the phone. Anything under
`alwaysHide` is never picked, so a streaming app cannot become the Music app. Restriction names
this Android version does not know are reported and skipped, so names for newer versions can be
added safely.

## Known limits

- **Google push notifications** run through Google Play services, which stays offline. The
  Notifications app keeps its own connection to your server instead.
- **Google Maps offline areas** must be refreshed at least once a year: Admin > Let Maps go online.
- **Security updates** are postponed. Allow them on purpose during a maintenance window.
- **NFC** is on by default. If you set it off, it can only be forced off on Android 15 and newer.
  The F22 has no NFC. The S23 FE runs Android 16.
- **Camera, microphone and location grants:** on some setups Android does not let a device owner grant
  these. The report says so. Turn on Admin > Allow permission prompts, allow them once, switch it off.
- **No photo grid anywhere:** the system photo picker is blocked with the gallery, so Messages cannot
  attach a photo. Add `com.google.android.providers.media.module` to `lockTaskExtras` to allow it.
## Next

- Notifications app (`com.rajadi.lockdown.notify`): built in [../notifications](../notifications/README.md),
  with Gmail and Slack in [../messages](../messages/README.md).
- Notes app (`com.rajadi.lockdown.notes`): built in [../notes](../notes/README.md). On the locked
  Android 16 emulator Keeper lists it as the second internet app with the microphone, and
  `verify-lockdown.ps1` passes 48 of 48 with both apps installed.
- Signed policy updates from your server, so the policy can change without reinstalling Keeper.

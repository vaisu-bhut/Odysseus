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
| Notifications (to build) | **Yes** | Notifications |
| Notes (to build) | **Yes** | Microphone for voice notes |
| Keeper Settings | No | Volume, brightness, screen timeout |

Everything else is hidden, has no internet, and has no camera, microphone, location or other sensors.
Wi-Fi, Bluetooth, hotspot and tethering are off. NFC is left on (set `"nfc": false` under `radios`
to force it off); payment apps stay hidden unless you add one under `apps`. Assistants and AI
(Google app, Gemini, Bixby, Circle to Search, Galaxy AI services), payments, stores, browsers,
Gallery, Quick Share, Secure Folder, DeX and Modes & Routines are hidden.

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
   changes, no date changes, no assistant screen reading, no autofill, no overlays, and more. Out of
   debug mode: no USB debugging, no factory reset from Settings, no safe mode.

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

- Notifications app (`com.rajadi.lockdown.notify`): built in [../notifications](../notifications/README.md)
  (phone to PC so far). Next: messages the other way, from your accounts to the phone.
- Notes app (`com.rajadi.lockdown.notes`): text and voice notes, synced to your cloud.
- Signed policy updates from your server, so the policy can change without reinstalling Keeper.

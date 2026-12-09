# Lockdown phone: Keeper

Keeper turns an Android phone into a calm phone for work. Play Store stays open, but social media,
short video, streaming, dating apps, games and every browser except Brave can never be on the phone.
Apps you install get the internet with short internet breaks, never during a call. Of the apps that
came with the phone, Keeper keeps a short list and hides the rest. It needs no root and no custom OS.
It uses Android's built-in "device owner" mode, the same mode companies use for managed phones.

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
| Maps (Organic Maps): works fully offline, with driving, walking, cycling and public transport directions | Map downloads only | Location (GPS) |
| Music | No | Audio files |
| Camera | No | Camera only, no microphone, no location. No gallery app |
| My Files | No | Music, map data, photos, recordings |
| Notifications ([../notifications](../notifications/README.md)) | **Yes** | Notifications |
| Notes ([../notes](../notes/README.md)) | **Yes** | Microphone for voice notes |
| Keeper Settings | No | Volume, brightness, screen timeout |
| Play Store | **Yes** | Installs anything that is not blocked. Google sign-in works |
| Your apps: anything from Play Store (Slack, Teams, WhatsApp, Zoom, LinkedIn, Brave...), plus Gmail and Meet | **Yes**, with internet breaks | Ask for permissions the normal way |

Everything else that came with the phone is hidden, has no internet, and has no camera, microphone,
location or other sensors.

**Maps downloads your area by itself.** Organic Maps (free, open source, no account, no ads)
downloads the map of the area you are in as soon as it is open on Wi-Fi; Boston is one 96 MB
download. Somewhere new, open Maps on Wi-Fi there and that area downloads too. It never downloads over
mobile data without asking, and its maps do not expire. Offline it gives driving, walking, cycling and
public transport directions (subway, train, light rail, bus, ferry), without live times or traffic.
Saved places (a bookmark for home, for example) stay on the phone. CoMaps is the second choice: the
same app family, but it routes by subway only. If neither is installed, Google Maps is used instead:
it stays offline, its offline areas are downloaded by hand inside Admin's **Let Maps go online**, and
offline it gives driving directions only.
Assistants and AI (Google app, Gemini, Bixby, Circle to Search, Galaxy AI services), payments,
Galaxy Store, Chrome and the other browsers, Gallery, Quick Share, Secure Folder, DeX and Modes &
Routines are hidden.

Radios and the cable (each can be changed in `policy.json`):

| | Locked phone | Opened from Admin (PIN), closes by itself |
|---|---|---|
| Wi-Fi | On, saved networks only. Only the internet apps get through, on any network | **Join a Wi-Fi network** (10 min): Wi-Fi settings, and a cafe or hotel sign-in page |
| Bluetooth | On, for the safe list only. Anything else that connects or pairs switches Bluetooth off, and Admin shows which device it was | **Pair a Bluetooth device** (10 min): what is paired when it closes becomes the safe list, and Bluetooth restarts so only those reconnect |
| USB | Charging and USB-C headphones. No file transfer, no USB drives or memory cards | **USB file transfer** (15 min) |
| NFC | On; payment apps stay hidden | |
| Hotspot, tethering | Off | |

`"wifi": false` and `"bluetooth": false` turn them off and lock them off instead. More on what can
and cannot get in: [../docs/s23-fe-risks-and-security.md](../docs/s23-fe-risks-and-security.md).

## Play Store, the blocklist and Brave

Play Store stays open, and you can sign in to Google there. An app you install shows on the home
screen at once, after the apps Keeper keeps. Installing from anywhere else (an APK file, the PC)
stays locked except inside Admin's **Allow installs from the PC**.

`blocked` in `policy.json` lists what can never be on the phone:

- **Apps by name** (78 names): Instagram, Facebook, Threads, X, Snapchat, Reddit, Pinterest, Tumblr,
  Bluesky, BeReal, Quora, TikTok, every YouTube app and client, Likee, Twitch, Kick, Rumble, 9GAG,
  Imgur, the Google app and Google News, Flipboard, Discord, Telegram, Netflix, Prime Video,
  Disney+, Hulu, Max, Peacock, Paramount+, Crunchyroll, Tinder, Bumble, Hinge, OkCupid, Galaxy
  Store, and every known browser. A name ending in `.*` takes the whole family: `com.instagram.*`
  also catches Instagram Lite.
- **Every game**: any app that tells Android it is a game.
- **Every browser except Brave**: any app that can open links to every website counts as a browser,
  whatever its name.

A blocked app installed from Play Store is uninstalled within a second or two. A blocked app that
came with the phone (Chrome, YouTube) cannot be uninstalled, so it stays hidden and cannot open.

Inside Brave, Keeper blocks 52 sites (the web versions of the blocked apps) and turns off private
tabs and Brave News, through Brave's managed settings, the way a company sets them. Open
`brave://policy` on the phone once to check that `URLBlocklist` is listed.

Allowed: Gmail, Google Meet, LinkedIn, Slack, Teams, WhatsApp, Zoom, and anything else that is not
on the list.

## Internet breaks

- After **25 minutes** in one of your apps without a pause, that app gets a **5-minute internet
  break**: while it is on screen, it cannot reach the internet. In the background it stays online,
  so calls and messages still arrive.
- Each app has its own count. It starts over once the app has been away for 5 minutes, so a quick
  switch to another app does not reset it.
- **Never during a call.** A call in WhatsApp, Teams, Slack, Zoom, Meet or the Phone app ends every
  break and pauses the count. Keeper sees calls the way Android does (the call audio mode), so any
  app's call counts.
- A quiet notification names the app and says when its break ends. The home screen shows "break
  till 3:45" next to it, and next to each of your apps the minutes used today.
- The apps Keeper keeps (Notifications, Notes, Play Store, Maps) and the system parts (Google
  sign-in and push messages, account sync, downloads) never get breaks.
- The numbers are in `breaks` in `policy.json`; `"enabled": false` turns breaks off.
- Breaks need usage access, given once from the PC (setup step 5). Without it, Admin shows a warning
  and an **Open usage access** button.

## How it stays locked

The rule is **default deny** for everything that came with the phone. Keeper lists what is allowed,
never what is blocked, so features that arrive in future Android versions are blocked without
changes. Apps you install yourself are the one exception: Play Store is open, and the blocklist says
what can never be installed.

1. **Hiding.** Any package that came with the phone and has an app icon or a home screen, but is not
   on the list, gets hidden, along with the names under `alwaysHide` and anything blocked. Apps
   from Play Store stay visible unless they are blocked. Keeper re-checks after every boot, after
   any app install or update, when an app it does not keep is switched on or gets an icon, and on
   its home screen every six hours.
2. **Kiosk mode (lock task)**, off now that Play Store is open (`"lockTask": false`): apps open
   normally and Android Settings opens, but the risky settings stay locked by the restrictions below.
   With `"lockTask": true` (and Play Store closed) only the allowed apps can open at all, an allowed
   app cannot pull another app's screen into its own window, the quick settings panel is disabled,
   and Android's Settings app cannot be opened. A short list of system screens may still appear:
   permission prompts, the in-call screen, the "open with" chooser, file and ringtone pickers,
   emergency alerts and Samsung SOS. In debug mode, and while Admin's **Allow USB debugging** is on,
   Android's "Allow USB debugging?" prompt may appear too, so a new PC can be allowed. A PC allowed
   with "Always allow from this computer" stays allowed: Keeper turns off Android's habit of
   forgetting it after 7 days without a connection.
3. **Firewall.** Keeper runs an always-on VPN in lockdown mode that drops every packet. The internet
   apps (Notifications, Notes, Play Store, and Maps for map downloads), your apps, and Google's
   system parts are routed around it. An internet break takes one of your apps off that list while
   it is on screen. If the firewall stops, lockdown mode blocks everything else.
4. **Permissions.** Each app Keeper keeps gets only the permissions listed for it. Every other app
   and service that came with the phone loses camera, microphone, location and the other sensors,
   except for the few system parts that emergency calls and Maps' GPS depend on. Your apps ask the
   normal way, and you decide.
5. **Restrictions.** No installs from outside Play Store, no new users or work profiles, no VPN or
   Private DNS changes, no date changes, no assistant screen reading, no autofill, no overlays, no
   file transfer over USB, and more. Google accounts can be added, and apps from Play Store can be
   uninstalled; Notifications, Notes and Maps cannot. Out of debug mode: no USB debugging, no
   factory reset from Settings, no safe mode. A restriction that is not in force after a pass is a
   FAIL in the report; only one that belongs to a newer Android version than the phone's is a
   warning.
6. **Background apps.** Nobody can force-stop the internet apps or clear their data, and Android
   never puts them in its "restricted" battery bucket, so messages and notes keep syncing. Deep
   sleep (Doze) is separate: the Notifications setup script adds that app to Android's battery
   allowlist from the PC, so right-away messages are not held for hours.
7. **Admin windows.** Every Admin switch (installs from the PC, Maps online for Google Maps, permission prompts, USB debugging,
   USB file transfer, joining Wi-Fi, pairing Bluetooth) opens one thing for a set number of minutes
   (`maintenance.minutes` in `policy.json`) and closes by itself: an exact alarm re-applies the
   policy on the minute, and so does the home screen if it shows after the time is up. A restart
   closes every window, and so does a clock set back to before a window was opened. Android
   Settings can open only inside the windows that need it.
8. **Admin PIN first.** **Lock this phone** stays greyed out until the Admin PIN exists, so a locked
   phone never has an Admin that anyone could claim.

Every pass writes a report: what was applied, what this Android version does not support, and what
failed. Open it from Admin.

## Project layout

```
app/src/main/assets/policy.json      the whole policy: apps, permissions, radios, restrictions
app/build.gradle.kts                 also checks policy.json before every build (checkPolicy)
app/src/main/java/com/rajadi/lockdown/
  enforce/Enforcer.kt                applies the policy through DevicePolicyManager
  policy/Policy.kt                   reads policy.json; keeps the last good one in case of a bad edit
  policy/FallbackPolicy.kt           built-in policy for a phone that never read a good policy.json
  firewall/FirewallVpnService.kt     the drop-everything VPN; also runs the internet-break check
  breaks/                            internet breaks: the 25/5 rule, which app is on screen, calls
  ui/HomeActivity.kt                 home screen, first-run review, "Lock this phone"
  ui/AdminActivity.kt                PIN-protected switches and the last report
  ui/SettingsActivity.kt             volume, brightness, screen timeout
  Keeper.kt, KeeperApp.kt            background work, package watcher
  state/PermissionLedger.kt          remembers permissions taken, so removal gives them back
  receivers/BootReceiver.kt          re-applies after restart and after Keeper is updated
  receivers/WindowCloseReceiver.kt   closes Admin windows on time, and re-checks them when the clock changes
  receivers/DebugRemoveReceiver.kt   removal from the PC while debugMode is on
  receivers/UninstallResultReceiver.kt  hides a blocked app that could not be uninstalled
app/src/test/                        unit tests: break rule, blocklist (gradlew.bat test)
tools/verify-lockdown.ps1            checks the lockdown on a connected phone or emulator
```

Stack: Kotlin, Jetpack Compose, Gradle (Kotlin DSL). No third-party libraries in the app (JUnit for
the tests).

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

   Then let Keeper switch off animations for the whole phone and keep this PC allowed for USB
   debugging (a device owner cannot give itself this permission). When the phone asks "Allow USB
   debugging?", tick **Always allow from this computer**:
   ```
   adb shell pm grant com.rajadi.lockdown android.permission.WRITE_SECURE_SETTINGS
   ```
   And give Keeper usage access, which internet breaks need (it sees which app is on screen):
   ```
   adb shell appops set com.rajadi.lockdown GET_USAGE_STATS allow
   ```
6. Install **Organic Maps** from Google Play (free, no account). Once the phone is locked, open Maps
   at home on Wi-Fi: the Boston map downloads by itself. Then, once, get the whole state: Menu >
   Download Maps > search Massachusetts > **Download all** (5 maps, about 230 MB on the phone).
   No other app can start a download inside Organic Maps, so this one tap stays a manual step.
7. Open Keeper. It lists which apps it found. Tap **Create the Admin PIN** and choose it; Keeper
   comes back to the list. **Lock this phone** stays greyed out until the PIN exists.
8. Tap **Lock this phone**. Long-press the clock to open Admin (PIN) and read the report.
9. The F22 has no T-Mobile data, so in Admin turn on **Wi-Fi for testing**. Apps stay firewalled.
10. Open Play Store, sign in to Google, and install Brave, Slack, Teams, WhatsApp and whatever else
    you use. Open `brave://policy` in Brave and check that `URLBlocklist` is listed.

## Test checklist

First run the automatic checks with the phone connected (debug build of Keeper). They cover icons,
kiosk mode, links and assistants, firewall, restrictions, radios, permissions, blocked apps, Brave's
sites and internet breaks:

```
powershell -ExecutionPolicy Bypass -File tools\verify-lockdown.ps1
```

Then check by hand what a script cannot:

- [ ] Home shows the allowed apps, then your apps. The app drawer cannot be reached.
- [ ] Pull down the status bar: notifications show; quick settings cannot add a Wi-Fi network, turn
      on the hotspot or change the VPN.
- [ ] Calls in and out, SMS in and out, emergency dialer from the lock screen.
- [ ] Install Slack or Teams from Play Store: it shows on home at once and works online.
- [ ] Install a blocked app from Play Store (Instagram, a game, Chrome): it is gone within seconds.
- [ ] Brave: `brave://policy` lists `URLBlocklist`; youtube.com does not load; no private tab.
- [ ] Use one of your apps for 25 minutes: it goes offline for 5 minutes while on screen, and a
      notification says until when. Start a WhatsApp or Meet call during the break: the break ends
      at once and the call works.
- [ ] Maps finds your location. Opened on Wi-Fi, it downloads the map of where you are without a
      tap. With Wi-Fi and mobile data off, it still shows the map and gives walking directions.
- [ ] Camera takes photos. Tapping the thumbnail does nothing (no gallery).
- [ ] My Files opens music and photos.
- [ ] Any non-internet app (for example Camera or Clock) cannot load anything online.
- [ ] Install the Notifications or Notes app with **Allow installs from the PC** on: it appears, is
      online, and installs from the PC are blocked again once the switch is off.
- [ ] Long-press the power button: Bixby or Gemini does not open.
- [ ] Wi-Fi: the saved network connects; a new one can only be added inside **Join a Wi-Fi network**;
      a cafe sign-in page opens during that window.
- [ ] Bluetooth: earbuds paired inside **Pair a Bluetooth device** reconnect after the window closes
      and appear on Admin's safe list. A phone or speaker that is not on the list cannot pair; if it
      does connect, Bluetooth switches off and Admin names it.
- [ ] USB: plugged into a PC, the phone only charges and the PC sees no files. USB-C headphones
      play. Inside **USB file transfer**, the PC can copy music.
- [ ] Each Admin window closes by itself at the time it shows.
- [ ] Restart the phone: everything is still locked, and every Admin window is closed.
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

On Android 13 the report lists five restrictions as not on this Android version (`no_add_private_profile`,
`no_assist_content`, `no_grant_admin`, `disallow_config_default_apps`, `no_ultra_wideband_radio`).
They belong to newer Android versions; the apps they would cover are hidden anyway.

17 Nov 2026, Maps that downloads itself (Android 16 emulator, location set to Boston, Wi-Fi):

| Check | Result |
|---|---|
| CoMaps installed inside **Allow app installs**: Keeper picks it as Maps, gives it location and the internet, hides Google Maps | Pass |
| First open: the F-Droid build asks once for the world overview map (59 MB; the Google Play build has it built in) | Pass |
| Boston map (`US_Massachusetts_Boston.mwm`, 100 MB) downloaded by itself seconds after the map opened, with its box left unticked | Pass |
| Admin no longer shows **Let Maps go online** | Pass |
| Notifications, Notes and Maps cannot be force-stopped; Notifications is on the battery allowlist | Pass |
| `verify-lockdown.ps1` | 57 passed, 0 failed (Android 13 emulator: 53, it has no Notifications or Notes installed) |

19 Nov 2026, Organic Maps as Maps (Android 16 emulator, location set to Boston, Wi-Fi):

| Check | Result |
|---|---|
| Organic Maps installed next to CoMaps: Keeper picks Organic Maps as Maps, gives it location and the internet, keeps it from being force-stopped, hides CoMaps | Pass |
| Boston map (`US_Massachusetts_Boston.mwm`, 96 MB) downloaded by itself after the one-time world map (F-Droid build), its box left unticked | Pass |
| Downtown Crossing to Harvard Square by transit: Red Line from Park Street, 16 min | Pass |
| Harvard Square to Watertown Square by transit: bus 71, 37 min | Pass |
| Northeastern to Harvard Square by transit: Green Line E 6 stops to Park Street, Red Line 4 stops, 23 min | Pass |
| An address (360 Huntington Avenue) found by search and saved to My Places | Pass |
| **Download all** for Massachusetts: Barnstable, Boston, Plymouth, Springfield and Worcester maps, 232 MB on the phone | Pass |
| A Chipotle's opening hours, phone and website shown from the downloaded map, no internet needed | Pass |
| `verify-lockdown.ps1` | 76 passed, 0 failed |

17-18 Nov 2026, fixes from an independent audit:

- The "Allow USB debugging?" prompt for a new PC was blocked by kiosk mode, and Android forgets an
  allowed PC after 7 days without a connection, which would have shut the adb escape hatch and the
  update path. The prompt may now appear in debug mode and while **Allow USB debugging** is on, and an
  allowed PC stays allowed (put back to Android's 7 days by **Remove lockdown**). The check script
  tests it.
- A mistake in `policy.json` crashed the home screen, the boot pass and the adb escape hatch. The
  build now checks the file first; on the phone Keeper falls back to the last good policy (or a
  built-in Phone, Messages, Contacts and Clock one) and the report shows a FAIL.
- A restriction Android did not apply showed as a warning only. It is now a FAIL, except names from a
  newer Android version, and the check script tests every restriction in `policy.json`.
- The phone could be locked before the Admin PIN existed, leaving Admin to whoever opened it first.
  **Lock this phone** now waits for the PIN.
- Permissions taken were written down only at the end of a pass, so one that stopped halfway lost
  them. Each one is now written down before it is taken, and **Remove lockdown** keeps (and reports)
  any it could not give back.
- The check script now fails with "cannot verify" when it cannot find the list of paired Bluetooth
  devices, instead of passing.
- An app switched on later (for example by a SIM change) is now hidden at once, not at the next check.
- A restart now closes every Admin window, and a clock set back to before a window opened closes it.
- Comments and docs no longer say only adb can send the debug commands: some privileged apps that
  came with the phone can too, which is why they only work in debug mode.
- A device that connected without pairing while **Pair a Bluetooth device** was open stayed
  connected afterwards. Bluetooth now restarts when the window closes (after the call, if one is
  on), so every link drops and only devices on the safe list reconnect, within seconds.

| Emulator | `verify-lockdown.ps1` | Also checked |
|---|---|---|
| Android 16 (API 36) | 76 passed, 0 failed (now checks every restriction in `policy.json`) | Closing **Pair a Bluetooth device** took the safe list and restarted Bluetooth; System UI on the kiosk list in debug mode; allowed PCs kept; no repeat passes from the new app-change watcher; a broken `policy.json` (a stray comma, `"wifi": "on"`) stops the build with the line or value named |
| Android 13 (API 33) | 67 passed, 0 failed, also after a restart | The five newer-Android restriction names show as "Not on this Android version", not failures; a restart closed an open **Allow app installs** window and blocked installs again |

9 Dec 2026, Play Store, blocklist and internet breaks (Android 16 emulator, Keeper updated in place
from the strict build):

| Check | Result |
|---|---|
| The update applied the new policy at once: kiosk off, Play Store and Gmail on home, Google services online, all 32 restrictions on | Pass |
| Test apps named like TikTok (`com.zhiliaoapp.musically`), marked as a game, and a plain browser: each uninstalled within 1-2 s of installing | Pass |
| A test work app: on home after the built-in apps, online, never hidden, also when installed while a pass was running | Pass |
| 1-minute test break: offline about 63 s in while on screen, online in the background, offline again on return, back online when the minute ended | Pass |
| Notifications, Notes and Maps cannot be uninstalled; apps from Play Store can | Pass |
| `verify-lockdown.ps1` | 77 passed, 0 failed |
| Unit tests (break rule, which app is on screen, blocklist) | 15 passed |

Fixed while testing: an app installed while a pass was already running was hidden for up to 25 s;
coming back to an app on a break could stay online for up to 5 s (Keeper now checks every 2 s
during a break); with uninstalls open, Notifications, Notes and Maps could have been uninstalled.

Not covered by the emulator: calls and SMS on a real network, Samsung's own apps and AI features,
NFC hardware, eSIM, battery behaviour. Those need the F22 and then the S23 FE. Brave's site list and
a real WhatsApp, Teams or Meet call during a break are also still to test on the phone.

## Moving to the Galaxy S23 FE

1. Test on the Android 16 emulator in Android Studio first, for the parts the F22 cannot show.
2. On the S23 FE: sign out of every account, delete Secure Folder, and turn off Auto Blocker
   (Settings > Security and privacy > Auto Blocker), which can block USB commands. No reset needed.
3. Same steps as the F22 from step 3. Check the S23 FE-only items: NFC on, Samsung Wallet hidden,
   Circle to Search and Gemini blocked, DeX blocked, eSIM data working.
4. When everything passes, set `"debugMode": false` in `policy.json`, rebuild, and update Keeper
   (Admin > Allow installs from the PC, `adb install -r`, switch off again). Keeper re-applies itself
   right after the update.
5. To update Keeper later, with debug mode off: Admin > **Allow USB debugging** and **Allow installs
   from the PC**, `adb install -r`, then switch both off. If the report says USB debugging is still
   off, Android Settings is open while that switch is on: turn on USB debugging in Developer options.
   The PC allowed during setup stays allowed; a new PC can be allowed while the switch is on.

## Undo

- While `debugMode` is true: Admin > **Remove lockdown**. Nothing on the phone is deleted, and
  every permission Keeper took is given back.
- Forgot the Admin PIN while `debugMode` is true: from the PC. Apps installed later cannot send
  this; a few privileged apps that came with the phone could, which is why it works only in debug
  mode. The PC allowed during setup stays allowed, and a new PC can be allowed in debug mode.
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
`alwaysHide` is never picked, so a streaming app cannot become the Music app. A restriction from a
newer Android version than the phone's is a warning in the report (Keeper and the check script keep a
short list of those); any other name that does not take effect, a typo included, is a FAIL.

**Blocklist and breaks:** add a package name to `blocked.packages` (a family ends in `.*`) or a site
to `blocked.sites`; take a name off to allow it. `userApps.preinstalled` makes an app that came with
the phone count as yours (Gmail, Meet, LinkedIn). The minutes are in `breaks`.

The build checks `policy.json` before anything else and stops on a mistake: a comma before `]` or
`}`, a missing comma, `"wifi": "on"`, `"internet": "yes"`, or a switch such as `debugMode` that is
not `true` or `false`. Run it alone with `gradlew.bat :app:checkPolicy`. If a broken file still
reaches the phone, Keeper keeps using the last policy it read there (or a built-in one with Phone,
Messages, Contacts and Clock only), the report shows a FAIL, and Admin and the adb escape hatch keep
working.

## Known limits

- **Brave's site list is not proven yet:** Brave was not on the emulator. Check `brave://policy` on
  the phone once. The list covers Brave only: a web page shown inside another app's own viewer is
  not checked against it.
- **Up to 2 seconds online** when you come back to an app on a break, before Keeper notices.
- **Calls are seen through Android's call audio mode**, which WhatsApp, Teams, Slack, Zoom and Meet
  set during a call. Not yet tried with a real call on the phone.
- **Breaks need usage access** from the PC (setup step 5). Without it there are no breaks, and
  Admin says so.
- **Organic Maps has no live times:** transit routes come from the map, not from timetables, so
  there are no "next bus in 4 minutes" times, no delays and no traffic. Check live times on the PC
  before a bus trip if they matter.
- **Google Maps instead of Organic Maps:** offline areas need a signed-in Google account, give driving
  directions only, are downloaded by hand inside Admin > Let Maps go online, and must be refreshed
  there at least once a year. Organic Maps needs none of that.
- **Security updates** are postponed. Allow them on purpose during a maintenance window.
- **NFC** is on by default. If you set it off, it can only be forced off on Android 15 and newer.
  The F22 has no NFC. The S23 FE runs Android 16.
- **Camera, microphone and location grants:** on some setups Android does not let a device owner grant
  these. The report says so. Turn on Admin > Allow permission prompts, allow them once, switch it off.
- **No photo grid anywhere:** the system photo picker is blocked with the gallery, so Messages cannot
  attach a photo. Add `com.google.android.providers.media.module` to `lockTaskExtras` to allow it.
- **A clock set back a little** while an Admin window is open stretches the window by that much. A
  step back past the time the window was opened closes it, and a restart closes them all.
- **Debug mode is for testing only:** besides adb, a few privileged apps that came with the phone can
  send the debug commands (remove the lockdown, test Bluetooth).

## Next

- Notifications app (`com.rajadi.lockdown.notify`): built in [../notifications](../notifications/README.md),
  with Gmail and Slack in [../messages](../messages/README.md).
- Notes app (`com.rajadi.lockdown.notes`): built in [../notes](../notes/README.md). On the locked
  Android 16 emulator Keeper lists it as the second internet app with the microphone, and
  `verify-lockdown.ps1` passes 48 of 48 with both apps installed.
- Signed policy updates from your server, so the policy can change without reinstalling Keeper.

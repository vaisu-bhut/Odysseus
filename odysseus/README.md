# Odysseus

Odysseus takes charge of an Android phone and keeps the time sinks out. Play Store stays open, but
social media, short video, streaming, dating apps, games and every browser except Brave can never
be on the phone. Samsung's own apps are hidden. Apps get short internet breaks, never during a call.
Everything else works as on any phone. Odysseus cannot be uninstalled: the only way out is the reset
PIN, which erases the phone. It needs no root and no custom OS. It uses Android's built-in "device
owner" mode, the same mode companies use for managed phones.

**The name:** Odysseus had himself tied to the mast so he could sail past the Sirens without giving
in. This app is the mast: you lock the phone once, and the feeds cannot pull you in. Its package
name is `com.odysseus`. A phone set up with an earlier build runs a different package: unlock it
from the PC (Undo, below), uninstall it, and set Odysseus up fresh.

- Test phone: Samsung Galaxy F22, Android 13, One UI 5.1
- Real phone: Samsung Galaxy S23 FE, Android 16, One UI 8.5
- Built for Android 16 (`targetSdk 36`), runs on Android 13 and newer (`minSdk 33`)

## What Odysseus does

1. **Samsung's own apps are hidden.** Every Samsung app with an icon (`com.samsung.*`, `com.sec.*`)
   is hidden, except the ones the phone needs:
   - Camera always stays (Google's camera app does not run on Samsung phones), and Gallery with it,
     since Camera opens its photos there.
   - Phone and Messages stay until an app that is not Samsung's is made the default Phone or
     Messages app (Google's, from Play Store). Samsung's Contacts stays as long as Samsung's Phone
     does.
   - Contacts, Clock, Calendar and My Files stay until Google's Contacts, Clock, Calendar and Files
     are installed. A hidden Clock would not ring its alarms, so move your alarms over first.
   - Bixby, Samsung Free, Edge panels and Secure Folder are hidden even though they have no icon.
   - The keyboard and Samsung's launcher (it draws the recent-apps screen) are never touched.

   Hidden apps keep their data until the phone is reset, but cannot be opened. Before locking, the
   setup screen lists everything that will be hidden. Phones of other brands have no Samsung apps, so
   nothing is hidden there.
2. **Blocked apps are removed.** `blocked` in `policy.json` lists what can never be on the phone:
   - **Apps by name** (78 names): Instagram, Facebook, Threads, X, Snapchat, Reddit, Pinterest,
     Tumblr, Bluesky, BeReal, Quora, TikTok, every YouTube app and client, Likee, Twitch, Kick,
     Rumble, 9GAG, Imgur, the Google app and Google News, Flipboard, Discord, Telegram, Netflix,
     Prime Video, Disney+, Hulu, Max, Peacock, Paramount+, Crunchyroll, Tinder, Bumble, Hinge,
     OkCupid, Galaxy Store, and every known browser. A name ending in `.*` takes the whole family:
     `com.instagram.*` also catches Instagram Lite.
   - **Every game**: any app that tells Android it is a game.
   - **Every browser except Brave**: any app with an icon that can open links to every website
     counts as a browser, whatever its name.

   One installed from Play Store is uninstalled within a second or two. One that came with the phone
   (Chrome, YouTube) cannot be uninstalled, so it stays hidden.
3. **Brave is the only browser.** Inside Brave, Odysseus blocks 52 sites (the web versions of the
   blocked apps) and turns off private tabs and Brave News, through Brave's managed settings, the way
   a company sets them. Open `brave://policy` on the phone once to check that `URLBlocklist` is listed.
4. **Internet breaks.**
   - After **25 minutes** in one app without a pause, that app gets a **5-minute internet break**:
     while it is on screen, it cannot reach the internet. In the background it stays online, so calls
     and messages still arrive.
   - Each app has its own count. It starts over once the app has been away for 5 minutes.
   - **Never during a call.** A call in WhatsApp, Teams, Slack, Zoom, Meet or the Phone app ends
     every break and pauses the count. Odysseus sees calls the way Android does (the call audio mode).
   - Every app with an icon that uses the internet gets breaks, except the default Phone and Messages
     apps and the ones under `breaks.exempt` (Settings, Play Store, Google Maps, Contacts, Camera).
   - A quiet notification names the app and says when its break ends. The home screen shows "break
     till 3:45" next to it, and next to each app the minutes used today.
   - Breaks need usage access (setup asks for it). It can be switched off later in Settings, so
     Odysseus fails closed: without usage access, every app that gets breaks has no internet (except
     during a call) until it is switched back on. A notification and the home screen say so, with a
     button that opens the right page.
5. **Odysseus protects itself, and nothing else.** It cannot be uninstalled (it is the device
   owner), force-stopped or cleared. These Android restrictions keep it and its breaks in place:
   no other VPN or Private DNS, no network reset (it would drop the VPN), no extra users, work
   profiles, clones or private spaces (apps there would be out of reach), installs only from Play
   Store, and no Android easter-egg game. With debug mode off, also: no USB debugging, no factory
   reset from Settings, no safe mode.

   **Left to you:** installing from Play Store, uninstalling or switching off any app (Google's
   included), Google sign-in, default apps, Wi-Fi, Bluetooth, NFC, hotspot, location, USB file
   transfer, and every permission (apps ask the normal way).
6. **The reset PIN is the only way out.** Long-press the clock on the home screen, enter the PIN,
   tap **Erase and reset**, then **Erase now**: the phone erases itself and restarts like new, with
   the apps it came with. Odysseus goes with it. Five wrong tries lock the PIN for five minutes.

## How it stays locked

- **Device owner.** Android will not uninstall or switch off a device owner, and only it can set the
  restrictions above.
- **Package watcher.** Odysseus is the home screen, so it is always running. Any app installed,
  updated, uninstalled or switched on or off is checked straight away: a blocked app is removed, a
  Samsung app hides or comes back when its replacement comes or goes, and the list of apps with
  breaks stays current. It also re-checks after every boot, when the default Phone or Messages app
  changes, and every six hours.
- **Breaks firewall.** An always-on VPN with "Block connections without VPN" off. Its tunnel holds only the app on a break
  (or, without usage access, every app with breaks) and drops its packets; every other app goes
  around it to the network as normal. Always-on starts it at boot, and no other VPN can replace it.
- **Report.** Every pass writes what was applied, what this Android version does not support, and
  what failed. A restriction that is not in force is a FAIL; one that belongs to a newer Android than
  the phone's is a warning. Read it after the reset PIN (below the Erase button).

## Project layout

```
app/src/main/assets/policy.json      the whole policy: Samsung's apps, blocklist, breaks, restrictions
app/build.gradle.kts                 also checks policy.json before every build (checkPolicy)
app/src/main/java/com/odysseus/
  enforce/Enforcer.kt                applies the policy through DevicePolicyManager; erases on reset
  policy/Policy.kt                   reads policy.json; keeps the last good one in case of a bad edit
  policy/FallbackPolicy.kt           built-in policy for a phone that never read a good policy.json
  firewall/FirewallVpnService.kt     the breaks tunnel; also runs the break check every few seconds
  breaks/                            internet breaks: the 25/5 rule, which app is on screen, calls
  ui/HomeActivity.kt                 home screen, setup (reset PIN, usage access, Lock this phone)
  ui/ResetActivity.kt                the reset PIN, Erase and reset, and the last report
  state/ResetPin.kt                  the PIN, stored as a salted PBKDF2 hash
  Odysseus.kt, OdysseusApp.kt        background work, package watcher
  receivers/BootReceiver.kt          re-applies after restart and after Odysseus is updated
  receivers/DebugRemoveReceiver.kt   unlock from the PC, debug mode only
  receivers/UninstallResultReceiver.kt  hides a blocked app that could not be uninstalled
app/src/test/                        unit tests: break rule, blocklist, Samsung apps (gradlew.bat test)
tools/verify-odysseus.ps1            checks the lock on a connected phone or emulator
```

Stack: Kotlin, Jetpack Compose, Gradle (Kotlin DSL). No third-party libraries in the app (JUnit for
the tests).

## Build

You need Android Studio (it brings Java and the Android SDK). Open this folder in Android Studio,
let it sync, then **Build > Build APK(s)**. The APK lands in `app/build/outputs/apk/debug/`.

**Releases.** Every push to `main` runs the policy check and unit tests on GitHub
(`.github/workflows/release.yml`). Once the release key is in the repository's secrets, it also
builds the release APK (optimized by R8: its screens run several times faster than the debug
build's), signs it, and publishes it as a GitHub Release, version `0.1.<run number><attempt>`. The
newest one is always at this link, with its SHA-256 next to it:

https://github.com/vaisu-bhut/Odysseus/releases/latest/download/odysseus.apk

**The release key**, made once on this PC. It asks for a password: use one password for both.
```
keytool -genkeypair -keystore %USERPROFILE%\odysseus-release.jks -alias odysseus -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Odysseus"
```
Then add four repository secrets (Settings > Secrets and variables > Actions): `KEYSTORE_BASE64` (the
file, base64: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\odysseus-release.jks")) | Set-Clipboard`
in PowerShell), `KEYSTORE_PASSWORD`, `KEY_ALIAS` (`odysseus`) and `KEY_PASSWORD` (the same password).
**Back the file and password up:** Android updates an app only with the key it was first installed
with, so without it a phone can only take a new build after a reset.

**On this PC**, `gradlew.bat assembleRelease` builds the same optimized APK, signed with this PC's
own key (`%USERPROFILE%\.android\debug.keystore`) like the debug build, so it installs over a test
build. It cannot update a phone running the build from the link, nor the other way round. The check
script needs the debug build (it reads Odysseus's report through `run-as`).

**No motion:** Odysseus sets Android's three animation speeds to zero for the whole phone, so every
screen opens and closes at once. This needs one permission from the PC (setup step 5). Set
`"animations": true` in `policy.json` to leave the phone's own setting alone.

## Set up a phone

1. **Back up anything you need, then sign out of every account** (Google, Samsung) and delete Secure
   Folder, or factory reset. Device owner setup refuses to run while any account is signed in.
   On the S23 FE also turn off Auto Blocker (Settings > Security and privacy > Auto Blocker), which
   can block USB commands.
2. Turn on USB debugging: Settings > About phone > Software information > tap Build number seven
   times, then Settings > Developer options > USB debugging.
3. Download `odysseus.apk` from the link above and install it from the PC (for the check script,
   install `app-debug.apk` instead):
   ```
   adb install odysseus.apk
   ```
4. Make it device owner. On Android 13:
   ```
   adb shell dpm set-device-owner com.odysseus/.admin.OdysseusAdminReceiver
   ```
   **On Android 16 (the S23 FE and the emulator)** that command is refused with "there are already
   some accounts on the device" even when there are none, because setup is already finished. Mark
   setup unfinished for a moment, run it, and mark it finished again. Run all five lines together
   and do not restart the phone in between:
   ```
   adb shell settings put secure user_setup_complete 0
   adb shell settings put global device_provisioned 0
   adb shell dpm set-device-owner com.odysseus/.admin.OdysseusAdminReceiver
   adb shell settings put secure user_setup_complete 1
   adb shell settings put global device_provisioned 1
   ```
   If the first attempt failed, Odysseus is left as a plain admin. Uninstall and reinstall it before
   trying again.
5. Let Odysseus switch off animations (a device owner cannot give itself this permission), and
   optionally give usage access from here instead of on the phone:
   ```
   adb shell pm grant com.odysseus android.permission.WRITE_SECURE_SETTINGS
   adb shell appops set com.odysseus GET_USAGE_STATS allow
   ```
6. Open Odysseus. **Ready to lock** says what will happen and lists every app that will be hidden or
   removed. Save anything you need from those apps now.
7. **Create the reset PIN.** Give it to someone you trust if you want the lock to hold against
   yourself. Then **Give usage access** (it opens the page: switch Odysseus on) unless step 5 did.
   **Lock this phone** stays greyed out until both are done.
8. Tap **Lock this phone**. Sign in to Google in Play Store, and install Brave and the Google apps
   that replace Samsung's (Phone, Messages, Contacts, Clock, Calendar, Files by Google). Make Google's
   Phone and Messages the defaults: Samsung's hide on their own. Open `brave://policy` in Brave and
   check that `URLBlocklist` is listed.

## Test checklist

First run the automatic checks with the phone connected (debug build of Odysseus). They cover
device owner, home, blocked apps, Samsung apps, Settings and links, the breaks firewall,
restrictions, Brave's sites, usage access and animations:

```
powershell -ExecutionPolicy Bypass -File tools\verify-odysseus.ps1
```

Then check by hand what a script cannot:

- [ ] Home lists every app that is not hidden, in name order. Samsung Notes, Health, Wallet, Galaxy
      Store and Samsung Internet are gone; Camera, Gallery and Settings are there.
- [ ] Calls in and out, SMS in and out, emergency dialer from the lock screen.
- [ ] Install Google's Phone and make it the default: Samsung's Phone hides within a minute of going
      back to the home screen. Calls still ring and connect.
- [ ] Install Google's Clock: Samsung's Clock hides. Alarms set in Google's Clock ring.
- [ ] Install a blocked app from Play Store (Instagram, a game, Chrome): it is gone within seconds.
- [ ] Uninstall an app you installed, and switch off a Google app in Settings: both work.
- [ ] Brave: `brave://policy` lists `URLBlocklist`; youtube.com does not load; no private tab.
- [ ] Use one app for 25 minutes: it goes offline for 5 minutes while on screen, and a notification
      says until when. Start a WhatsApp or Meet call during the break: the break ends at once and the
      call works.
- [ ] Switch off Odysseus's usage access in Settings: apps with breaks lose the internet and a
      notification says why; switching it back on brings them back within seconds.
- [ ] Wi-Fi, Bluetooth and USB file transfer work as normal. Settings > VPN cannot be changed.
- [ ] Long-press the side key: Bixby does not open.
- [ ] Restart the phone: everything is still in place.
- [ ] The report (after the reset PIN) shows no FAIL lines. WARN lines say what this Android
      version cannot do.
- [ ] Last, and only when you mean it: the reset PIN erases the phone.

## Tested so far

9 Dec 2026, the reset-only design (Android 16 emulator, Google Play image, set up fresh):

| Check | Result |
|---|---|
| Setup screen lists what will be hidden (Chrome, Google, YouTube, YouTube Music); **Lock this phone** waits for the PIN and usage access | Pass |
| First pass: 0 failures; Odysseus cannot be stopped or cleared; 10 of 10 restrictions on | Pass |
| Home lists every visible app; Google's apps, Play Store and Settings keep their icons; Settings and Wi-Fi settings open | Pass |
| Blocked apps that came with the phone are hidden and cannot open; no app is protected from uninstalling | Pass |
| Breaks tunnel holds only Odysseus; every other app goes around it ("Block connections without VPN" off) | Pass |
| Usage access switched off: the 9 apps with breaks went into the tunnel, Google Maps (exempt) did not, the notification showed; switched back on: only Odysseus again | Pass |
| Wrong PIN refused; right PIN opens **Erase and reset** with a second confirmation | Pass |
| Erase with factory reset locked in Settings (as with debug mode off): Android accepted the request and started its own factory reset | Pass |
| The erase itself | Not testable on the emulator: its images cannot reboot into recovery ("uncrypt failed"), so Android logged the failure and Odysseus said so. A real phone erases at this point. |
| `verify-odysseus.ps1` | 48 passed, 0 failed |
| Unit tests (break rule, which app is on screen, blocklist, Samsung apps) | 20 passed |

Earlier builds (14 Nov to 9 Dec 2026) were a strict default-deny phone with a curated app list,
Admin windows and Wi-Fi and Bluetooth locks; their blocklist, browser and break code carries over
unchanged and was tested then: test apps named like TikTok, marked as a game, or a plain browser were
each uninstalled within 1-2 s of installing, and a 1-minute test break cut an app off while on screen
and gave it back when the minute ended. Git history has the details.

Not covered by the emulator: Samsung's own apps (the hiding rules are unit-tested, not tried on a
Samsung), the erase itself, calls and SMS on a real network, a real WhatsApp, Teams or Meet call
during a break, Brave's site list, battery behaviour. Those need the F22 and then the S23 FE.

## Moving to the Galaxy S23 FE

1. Test everything above on the F22 first.
2. On the S23 FE, follow **Set up a phone**. Check the S23 FE-only items: Samsung Wallet, Bixby and
   Galaxy Store hidden, Camera and Gallery working, eSIM data working.
3. When everything passes, set `"debugMode": false` in `policy.json` and push to `main`. Download the
   new `odysseus.apk` and install it over the old one with `adb install -r odysseus.apk`. Odysseus
   re-applies itself right after: USB debugging, factory reset from Settings and safe mode lock, and
   from then on the reset PIN is the only way out.

**Updates.** A locked phone installs apps only from Play Store, so tapping a downloaded
`odysseus.apk` does nothing. While debug mode is on, `adb install -r odysseus.apk` from the PC
updates in place. With debug mode off, USB debugging is locked too, so the phone keeps the build it
has until it is reset (see Next).

## Undo

- **The reset PIN** erases the phone. That is the only way out on the real phone.
- **Forgot the PIN:** a full wipe from the recovery menu (power + volume keys) erases the phone too.
- **While `debugMode` is true** (testing only), the PC can unlock without erasing: every hidden app
  comes back, the restrictions and the breaks firewall go, and Odysseus becomes a normal app that can
  be uninstalled. Apps installed later cannot send this; a few privileged apps that came with the
  phone could, which is why it works only in debug mode.
  ```
  adb shell am broadcast -a com.odysseus.action.UNLOCK_PHONE -n com.odysseus/.receivers.DebugRemoveReceiver
  ```
  It runs after any pass already in progress, so give it up to half a minute.

## Changing the policy

Edit `app/src/main/assets/policy.json` and rebuild:

- **Blocklist:** add a package name to `blocked.packages` (a family ends in `.*`) or a site to
  `blocked.sites`; take a name off to allow it.
- **Samsung's apps:** `samsungApps.keep` always stay; `untilReplaced` names each Samsung app with
  the apps that replace it (`default:dialer` and `default:sms` mean an app that is not Samsung's is
  the default); `needs` keeps what a kept app depends on; `alsoHide` hides parts with no icon.
- **Breaks:** the minutes are in `breaks`; add apps that should never get breaks to `breaks.exempt`;
  `"enabled": false` turns breaks off.
- **Restrictions:** Android user restriction names. A name from a newer Android than the phone's is
  a warning in the report; any other name that does not take effect, a typo included, is a FAIL.

The build checks `policy.json` before anything else and stops on a mistake: a comma before `]` or
`}`, a missing comma, a family pattern like `com.face*`, or a switch such as `debugMode` that is not
`true` or `false`. Run it alone with `gradlew.bat :app:checkPolicy`. If a broken file still reaches
the phone, Odysseus keeps using the last policy it read there (or a built-in one with a shorter
blocklist), and the report shows a FAIL.

## Known limits

- **The erase is untested on a real phone.** The emulator proved Android accepts it with factory
  reset locked; the reboot into recovery needs a real phone. Try it on the F22 before trusting it
  on the S23 FE.
- **Samsung's apps are matched by package name.** One UI may add apps under other names (Microsoft,
  Netflix and Spotify come preinstalled too); those stay unless they are blocked. Spotify, Outlook
  and OneDrive are not on the blocklist.
- **Brave's site list is not proven yet:** Brave was not on the emulator. The list covers Brave only:
  a web page shown inside another app's own viewer is not checked against it.
- **A browser without a link handler** (an app with its own address bar that does not offer to open
  links) is not recognised as a browser. Add it to `blocked.packages` if one turns up.
- **Up to 2 seconds online** when you come back to an app on a break, before Odysseus notices.
- **Calls are seen through Android's call audio mode**, which WhatsApp, Teams, Slack, Zoom and Meet
  set during a call. Not yet tried with a real call on the phone.
- **Without usage access, WhatsApp and Teams calls cannot come in** (those apps have no internet
  until access is back). Phone calls are not affected.
- **Debug mode is for testing only:** besides adb, a few privileged apps that came with the phone can
  send the unlock command.

## Next

- Updates on a locked phone: Odysseus could fetch and install new builds from the release link
  itself (a device owner may install without asking), so phones stay current with debug mode off.

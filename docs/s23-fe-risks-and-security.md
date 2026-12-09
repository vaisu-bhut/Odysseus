# Before the S23 FE: what can break, how to get out, and what can get in

Written 16 Nov 2026, rewritten 9 Dec 2026 for the reset-only design. Short version:

- **The only way out is the reset PIN, and it erases the phone.** Odysseus cannot be uninstalled.
  While `debugMode` is on (testing only), the PC can still unlock it without erasing anything.
- **The erase is not yet proven on a real phone.** Android accepted it on the emulator, but the
  emulator cannot restart into recovery. Try it on the F22 before locking the S23 FE.
- **The real risks are around the edges:** Samsung's apps disappear (Clock alarms included), blocked
  apps installed from Play Store are uninstalled with their data, and a reset wipes everything that
  is not backed up.
- **Calls and texts are not touched.** Odysseus takes no permission away, and the default Phone and
  Messages apps never get internet breaks.

## 1. Ways out

| Way out | What happens | When |
|---|---|---|
| **Reset PIN** | Long-press the clock, enter the PIN, **Erase and reset**, **Erase now**. The phone erases itself and restarts like new, with the apps it came with. Odysseus goes with it | Always |
| **Recovery menu** (power + volume keys) | Same: a full erase | Always, for a lost PIN |
| **PC unlock** | Every hidden app comes back, the restrictions and breaks go, Odysseus becomes a normal app. Nothing is erased | Debug mode only |

The PC unlock is one command (README, Undo). USB debugging stays on in debug mode for exactly this.
Allow the PC once with **Always allow from this computer**. Apps installed later cannot send the
command; a few privileged apps that came with the phone could, which is one more reason debug mode
is for testing only.

**After an erase, Android may ask for the Google account that was on the phone** (factory reset
protection). Know that account's password before you erase.

Five wrong PIN tries lock the PIN for five minutes. Give the PIN to someone you trust if the lock
should hold against yourself; keep a copy somewhere safe either way.

Odysseus's start-up code is written so it cannot crash: a crash there would also take down the home
screen, which lives in the same app. That includes a mistake in `policy.json`: the build checks the
file and stops on one, and if a broken file still reaches the phone, Odysseus keeps using the last
good policy (or a built-in one), the report shows a FAIL, and the reset PIN keeps working.

## 2. Preparing the phone

Android only lets an app become device owner on a phone with **no accounts and no Secure Folder**:

| Step | What you lose | Do this first |
|---|---|---|
| Sign out of Google | Nothing in the cloud. Sign in again after locking | Check contacts and photos are synced |
| Sign out of Samsung | Samsung Wallet cards (Wallet is hidden afterwards anyway). Find My Mobile turns off | Note which cards are in Wallet |
| Delete Secure Folder | **Everything inside it** | Move files out first |
| Turn off Auto Blocker | Nothing (it blocks USB commands) | Turn it back on after setup if you like |

**What locking takes away:**

| | What to know | Do this first |
|---|---|---|
| **Samsung Notes, Health, Wallet, Members, Galaxy Store, Samsung Internet, Bixby** | Hidden. Their data stays until a reset, but they cannot be opened | Export or copy anything you need |
| **Samsung Clock** | Stays until Google's Clock is installed, then hides. **A hidden Clock does not ring its alarms** | Set your alarms again in Google's Clock right after installing it, and check one rings |
| **Samsung Phone, Messages, Contacts** | Stay until another app is the default Phone or Messages app. If you later uninstall Google's, Samsung's come back | Test a call and a text after switching |
| **Samsung Calendar, My Files** | Stay until Google's Calendar and Files are installed | Sync calendar events to Google first |
| **Camera, Gallery, keyboard, Samsung's launcher** | Never hidden | |
| **Blocked apps** (Instagram, Telegram, Discord, games, other browsers...) | One from Play Store is **uninstalled with its data**. One that came with the phone (Chrome, YouTube) is hidden | Save chats, photos and logins from them |

**Because the reset PIN erases everything,** keep the phone backed up all the time, not just once:
Google's phone backup on, photos in Google Photos, and 2FA codes that survive a reset (Google
Authenticator with cloud sync, or backup codes kept elsewhere). Before the first setup, also make a
full backup to the PC with Samsung Smart Switch.

**Suggested order:**
1. Back up.
2. On the F22: set up, lock with debug mode on, run the check script and the README checklist, then
   try the reset PIN for real.
3. On the S23 FE: set up with debug mode on, and test calls in and out, texts, the emergency dialer,
   alarms in Google's Clock, and a WhatsApp or Meet call during an internet break.
4. After a few days, install the release build with debug mode off.

## 3. Security: is there any way around it?

| Way around | State on the locked phone |
|---|---|
| **Uninstall, switch off, force-stop or clear Odysseus** | Not possible: it is the device owner, and Android greys these out |
| **Another VPN or Private DNS** (to skip breaks) | Locked |
| **Network reset** (it would drop the breaks firewall) | Locked |
| **Extra users, work profile, clone apps, private space** (apps there would be out of reach) | Locked |
| **Installing a blocked app from Play Store** | Uninstalled within a second or two |
| **Installing an APK** (from a file, USB, Bluetooth or another store) | Locked: installs come only from Play Store. A blocked app that got in anyway would still be removed |
| **A browser under another name** | Any app with an icon that opens links to every website counts as a browser and is removed. One without that link handler is not recognised; add it by name |
| **The web version of a blocked app** | 52 sites blocked inside Brave, and Brave's private tabs are off. A page shown inside another app's own web viewer is not checked |
| **Switching off usage access** | Fails closed: every app with breaks loses the internet (except during a call) until it is back on |
| **Factory reset from Settings, safe mode, USB debugging** | Locked once debug mode is off. The recovery menu can always erase the phone, which is a way out, not a way around |
| **Bixby, the Google app** | Hidden or blocked |

**Left to you on purpose:** Wi-Fi, Bluetooth, NFC, hotspot, USB file transfer, location, default
apps, accounts, every permission, and installing or uninstalling anything from Play Store. None of
these brings back a blocked app or skips a break. Public Wi-Fi is as safe as on any phone: the apps
that matter use HTTPS, and sign-in pages open as normal.

**What still gets through:** an app that is not on the blocklist but has a feed of its own (LinkedIn,
a news app, Spotify's video clips). Breaks limit it; add its name to `blocked.packages` to remove
it.

**What you still need to do yourself:**
- Set a screen lock (PIN or password). Odysseus does not force one, and the reset PIN is separate:
  it protects the erase, not the phone.
- Turn debug mode off once testing is done. With debug mode on, any PC you have allowed for USB
  debugging can unlock the phone.

## 4. Calls, texts and work apps

**Why calls and texts are safe by design.** A call or a text goes over the cell network through the
phone's own telephony service, which Odysseus never hides. Odysseus takes no permission from any
app (every app asks the normal way), and its firewall only ever holds an app on a break. The
default Phone and Messages apps never get breaks, so RCS chat, picture texts and visual voicemail
keep their internet. Emergency calls always go through, even from the lock screen.

The bug found on 17 Nov (Google's Phone, Messages and Contacts would not work without every phone,
SMS and contacts permission, which the old design withheld) cannot happen now: nothing is withheld.

**Slack, Gmail, Teams and WhatsApp** are ordinary apps from Play Store. Their notifications come
through Google's push service and they stay online in the background, so calls and messages arrive.
They get internet breaks only while on screen, and never during a call.

**Not testable on an emulator.** Try each on the F22, then the S23 FE, with debug mode on:

| Test | If it fails |
|---|---|
| Call in (screen on and off), call out, hang up | Unlock from the PC, then report it |
| Text in and out, a picture text, a group text | Same |
| Switch to Google's Phone and Messages: Samsung's hide, calls and texts still work | Make Samsung's the default again (uninstall Google's if Samsung's is already hidden) |
| A call on a Bluetooth headset or in the car | Same as the first row |
| Wi-Fi calling: airplane mode on, Wi-Fi on, call someone | Turn Wi-Fi calling off; calls then use the cell network only |
| Emergency: open the emergency dialer from the lock screen (do not place a call) | Same as the first row |
| A WhatsApp or Meet call during an internet break | The break should end at once; if not, report it |

## 5. Found and fixed in this round (9 Dec)

| Part | Problem | Fix |
|---|---|---|
| Check script | The blocked-app check passed without looking: Android's package list skips hidden apps | Lists hidden apps too, and matches names exactly |
| Check script | The breaks tunnel looked fuller than it was: Android's ad sandbox processes were counted | Counts real apps only |
| Reset | When Android took the erase request but did not restart (as on the emulator), Odysseus said "no reason given" | Says what happened, and puts every lock back |
| Package watcher | Hiding an app sends the same signal as uninstalling one, which could set off another pass | Reacts only to real uninstalls |
| Default apps | Android tells no app when the default Phone or Messages app changes, so Samsung's stayed visible | The home screen checks on every return and runs a pass when they changed |
| Breaks | Without usage access, breaks quietly stopped | Fails closed, with a notification and a button to fix it |

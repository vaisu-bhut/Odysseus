# Before the S23 FE: what can break, how to undo it, and what can get in

Written 16 Nov 2026, after the second round of testing. Short version:

- **Keeper itself is fully undoable** while `debugMode` is on: one button (or one adb command) brings
  the phone back to exactly how it was, apps and permissions included.
- **The real risk is in the preparation**, not in Keeper: signing out of accounts, deleting Secure
  Folder, and hiding WhatsApp, banking and 2FA apps. Plan those before you start.
- **Calls and texts** use the allowed Phone and Messages apps. They are tested on emulators only
  so far; test them on the S23 FE with debug mode still on.

## 1. What Keeper changes, and how each part is undone

| Keeper does | Data lost? | Undone by |
|---|---|---|
| Hides apps (WhatsApp, Chrome, Play Store, banking...) | No. Hidden, not uninstalled; their data stays | Remove lockdown shows them again |
| Takes away permissions (camera, mic, location...) | No | Remove lockdown gives back every one it took (85 on the Android 13 emulator test) |
| Kiosk mode, home screen, firewall, restrictions | No | Remove lockdown clears them all |
| Becomes device owner | No | Remove lockdown removes it; Keeper can then be uninstalled |

How to get out, easiest first:

1. **Admin > Remove lockdown** (needs the Admin PIN; only while `debugMode` is true).
2. **Forgot the PIN** (debug mode only): from the PC,
   `adb shell am broadcast -a com.rajadi.lockdown.action.REMOVE_LOCKDOWN -n com.rajadi.lockdown/.receivers.DebugRemoveReceiver`.
   USB debugging stays on in debug mode for exactly this.
3. **Last resort:** a factory reset from the recovery menu (power + volume keys). This erases the
   phone, so it only matters once debug mode is off and the PIN is lost. Back up first (below).

Keeper's start-up code is written so it cannot crash: a crash there would also take down the home
screen and the adb escape hatch, which live in the same app.

## 2. The real blast radius: preparing the phone

Android only lets an app become device owner on a phone with **no accounts and no Secure Folder**.
That preparation is the part that can cost you something:

| Step | What you lose | Do this first |
|---|---|---|
| Sign out of Google | Nothing in the cloud. On the phone, Google sync stops until you sign in again | Check contacts and photos are synced |
| Sign out of Samsung | Samsung Wallet cards are removed and must be added again. Find My Mobile turns off | Note which cards are in Wallet |
| Delete Secure Folder | **Everything inside it** | Move files out of Secure Folder first |
| Turn off Auto Blocker | Nothing (it blocks USB commands) | Turn it back on after setup if you like |

What being locked means for your accounts:

- **WhatsApp** is hidden, not removed. People see you as offline, and messages wait on WhatsApp's
  servers (it keeps undelivered messages for 30 days). They arrive when you unhide it.
- **Banking and 2FA apps** are hidden. Move 2FA to SMS codes (Messages works) or to another
  device before you lock.
- **RCS chat** in Messages needs the internet, which Messages does not get. Turn off RCS chats in
  Messages before locking. Otherwise texts from other Android phones may arrive late or need
  resending as SMS.
- **Visual voicemail** needs the internet. Calling voicemail still works.
- **Picture and group texts (MMS)** and **Wi-Fi calling** are untested. Test both on the S23 FE
  while debug mode is on.
- **Factory reset protection** needs a Google account on the phone. Signing in to Google again
  after Keeper is device owner (README step 6) brings it back. Without it, a thief who wipes the
  phone can set it up as new.

**Backup first:** Samsung Smart Switch to the PC. It covers apps' data, messages and settings, and
it is the one thing that makes a full reset harmless.

**Suggested order on the S23 FE:**
1. Back up.
2. Keep `debugMode` true.
3. Lock, and test calls in and out, SMS and MMS, the emergency dialer, alarms and the
   Notifications app.
4. Only after a few days, rebuild with debug mode off.

## 3. Slack: what reaches the phone

| Message | Before today | Now |
|---|---|---|
| Direct message, including replies in a DM thread | right away | right away |
| Group direct message | digest | digest |
| Channel message that @mentions you (top level or in a thread) | right away | right away; you now follow that thread |
| Reply in a channel thread you started, wrote in or were mentioned in, **without** mentioning you | **dropped** | right away |
| `@here`, `@channel`, `@everyone`, a user group | **dropped** | digest |
| A word from your keyword list (`slack.keywords` in rules.json) | not available | right away |
| Other channel chatter, bots, edits, deletions | dropped | dropped |

Threads you write in from your PC count too: Slack tells the service about your own messages, so
it follows those threads the way Slack does. Replying from the phone also follows the thread.

**Could a message be missed?**
- **Inbox down:** messages are kept for up to 7 days and sent once it is back. Before today, Slack
  gave up after about an hour of retries and the message was lost.
- **Wrong token or address after a change:** messages are kept until that is fixed. Before today
  they were thrown away.
- **Messages service itself down:** Slack retries for about an hour. After that a message is lost,
  and Slack may pause the app's events if failures go on.
- **Not covered:** an edit that adds a mention to an old message; reactions; huddles and calls.

**Could a reply go to the wrong thread?** No.
- Each message keeps its exact channel and thread on the server; the phone only holds an opaque key.
- A reply to a channel message always goes into that message's thread, never into the channel.
- A reply to a DM goes to the DM, or to its thread if it came from one.
- A reply is sent once even if two checks overlap or an answer gets lost on the way.

## 4. Gmail: several accounts

Connect any number of Google accounts (Gmail or Google Workspace) with one Google OAuth client:
`tools\gmail_login.py --label work`, then `tools\put-secrets.ps1 -GmailAccount work`.

- The phone shows which address each mail came to.
- A reply goes out from that same address.
- The same mail sent to two of your addresses shows once.
- Mail between your own accounts is skipped.

A work or school Workspace account may need its admin to allow the app. Outlook or Microsoft 365
mail (some university addresses) is not Gmail and would need its own connector.

## 5. Security: is there any other way in?

The two internet apps are the only way online. Every other way into the phone, and its state:

| Way in | State on the locked phone |
|---|---|
| **Internet** | Only Notifications and Notes get through the firewall. Every other app, Google Play services included, has none, on any network |
| **Wi-Fi** | On, for saved networks only. Adding, changing or forgetting a network needs Admin > **Join a Wi-Fi network** (PIN, closes by itself after 10 min) |
| **Bluetooth** | On, for the **safe list** only: the devices paired during Admin > **Pair a Bluetooth device** (PIN, 10 min). Pairing, file sharing and Bluetooth settings are locked. If anything else connects or pairs, Bluetooth switches off at once and Admin shows which device it was, until you turn it back on there (tested with one emulator trying to pair with the other). Android gives apps no way to drop just one device, so the whole radio goes off |
| **USB cable** | Charging and USB-C headphones only. File transfer to a PC and USB drives need Admin > **USB file transfer** (PIN, 15 min). USB debugging is off once debug mode is off (Admin can open it for 30 min to update Keeper) |
| **NFC** | On (your choice), but payment apps are hidden and nothing that could open a tag's link is installed |
| **New apps** | Installs blocked; Admin > Allow app installs (PIN, 15 min) |
| **Android Settings** | Cannot open, except inside the PIN windows that need it (Wi-Fi, Bluetooth, USB) |
| **Accounts, users, VPN, Private DNS, date, tethering** | Locked |
| **Factory reset, safe mode** | Locked once debug mode is off. A reset from the recovery menu is always possible, and it wipes the phone |
| **Assistants and AI** (Gemini, Bixby, Circle to Search) | Hidden |
| **Lock screen** | Widgets and shortcuts off |

Every Admin switch now closes by itself, on the minute (an exact alarm), and also the moment the
home screen shows after its time is up. Nothing can be left open by mistake.

**What you still need to do yourself:**
- Set a screen lock (PIN or password) on the phone. Keeper does not force one.
- Turn debug mode off once testing is done. With debug mode on, any PC you have authorised for USB
  debugging can control the phone.
- Allow system updates now and then: Keeper postpones them, so security fixes wait for you.

## 6. Public Wi-Fi: can you use it, and is it harmful?

**Yes, you can.**
1. Admin > Join a Wi-Fi network.
2. Pick the network.
3. If it has a sign-in page (cafés, hotels), that page can open and go online during those
   10 minutes.

After that, the phone uses the network like any saved one.

**Is it harmful? Low risk:**
- **Same firewall on every network:** only the two apps send or receive anything; the rest of the
  phone stays offline on public Wi-Fi exactly as on mobile data.
- **Encrypted:** both apps use HTTPS (the release build refuses anything else), so the network
  cannot read or change your messages or your token.
- **What the network sees:** that the phone talks to AWS, and when, but not what.
- **Sign-in pages:** a café sign-in usually expires after a few hours. When it does, the two apps
  stop getting through until you sign in again, which needs the PIN. That is the main annoyance.
- **Look-alike networks:** someone can create a network with the same name as a saved open one,
  and the phone may join it. Because of the firewall and HTTPS, that gives them nothing useful.
  Still, forget open networks you will not use again (during a Join window).

## 7. Bugs found and fixed in this round

From my own testing and two independent reviews (messaging code, then Keeper):

| Part | Bug | Fix |
|---|---|---|
| Messages | A mail deleted before it was read stopped Gmail forever | Skipped |
| Messages | A mail with a very long header chain was refused and blocked all mail after it | Header shortened to fit; a refused message never blocks the rest |
| Messages | Long messages in Hindi, Chinese or emoji were refused as too large | Sent as plain UTF-8; inbox limit 16 KB |
| Messages | Inbox down for over an hour lost Slack messages | Kept up to 7 days |
| Messages | A wrong token or address threw messages away | Kept until fixed |
| Messages | 100+ new mails at once stalled every check, and replies with them | Each check saves its progress; replies go first |
| Messages | Two overlapping checks could send a reply twice | Claimed before sending; no automatic re-runs |
| Messages | A reply whose result got lost was sent again | Remembered as sent |
| Messages | One broken reply blocked all the others | Handled one by one |
| Messages | `<@UME2>` counted as a mention of `UME`; a keyword followed its thread for 90 days | Exact mention match; keywords don't follow |
| Inbox | A failure between its two writes lost a message or reply for good | One transaction |
| Inbox | A reply behind 1,000 older ones was never sent | Separate list of waiting replies |
| Inbox | A reply written a moment ago could look missing | Strongly consistent reads |
| Phone | A new note or reply could wait hours behind an old retry delay | Sends right away |
| Keeper | Admin switches stayed on until turned off by hand | All close by themselves |
| Keeper | The check script could pass a restriction that was not active | Reads only the active ones |
| Keeper | The Bluetooth guard never heard "connected" or "paired" (they come from the Bluetooth app) | Receives them; proven by one emulator trying to pair with the other |
| Keeper | Settings opened from Admin could stay on screen after its window closed | Opens on its own and is shut |
| Keeper | "Turn Bluetooth back on" trusted an unknown paired device again | Paired devices checked as soon as Bluetooth is on |
| Keeper | The safe list was taken before pairing was locked again | Locks first, list last |
| Keeper | Each pass briefly lifted the Wi-Fi and Bluetooth locks | Touched only to switch a radio on |
| Keeper | The check script let Maps online and unknown paired devices pass | Checked |

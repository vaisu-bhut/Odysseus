# Calm Inbox (Windows widget)

A small window in the bottom-right corner of the screen, above the taskbar, that shows what
the phone sent, and the notes written on it. Built with Tauri 2: it uses the browser engine
already in Windows, so the app is small and light enough to run all the time.

Two tabs: **Messages** (notes sent to the PC from the Notifications app) and **Notes** (the
phone's Notes app, see [../../notes](../../notes/README.md)).

- **Starts with Windows** (switch in Settings) and lives in the tray. Left-click the tray icon to
  show or hide it; right-click for Show and Quit. Closing the window hides it to the tray.
- **Checks the inbox every 30 seconds**, and right away when you open it. New messages get a
  Windows notification and a mark until you have looked at the window.
- Each message: **Copy**, **Dismiss**, and web links that open in your browser. Messages that
  were written while the phone had no signal say when they were written and when they arrived.
  Dates from another year show the year.
- A dismissed message stays gone, even when a check already under way still had it. A link that
  does not open says so in the footer.
- **Keep on top** (pin button), **drag** it by the title bar, **only one copy** ever runs.
- A request that hangs gives up after 20 seconds (a recording download after 5 minutes), so a
  bad connection never stops the checks. A check still running when Settings are saved drops
  what it got and checks again with the new ones.
- If the widget's storage on this PC is full, the footer says so. Nothing is skipped: what did
  not fit is fetched again after a restart.

Notes tab:
- **Every note from the phone**, newest change first, with search. Notes are edited on the phone
  only; here they are read, copied and played. Edits and deletions on the phone show up here too.
- **Voice notes play** with a short-lived link: nothing is stored on the PC unless you ask.
- **Optional folder:** in Settings, give a folder (for example one inside OneDrive or Google
  Drive). Each note is then also kept there: text notes as `.md` files, voice notes as `.m4a` plus
  a `.md` with the caption. Names are `2026-11-17 Groceries (2bd0e4a1).md`: the title (cut to
  about 120 bytes) and the first 8 characters of the note's id. Renamed and deleted notes are
  renamed and deleted there too; a change of capitals only keeps the same file. Calm Inbox only
  ever writes plain file names into that one folder.
- A note that cannot be saved there (folder offline, file open elsewhere) is tried again after
  1 minute, then 2, 4, 8... and at most every hour; the footer says how many and why. Recordings
  are copied three per check, so a new folder fills in over a few checks. A change counts as
  done only once its files are written, so quitting part way loses nothing. Folder work runs off
  the window's thread: a slow network folder never freezes it.
- Checks the notes service every minute, and when the tab is opened.

## Build

Needs Node, Rust and Microsoft's C++ Build Tools (all installed on this PC).

```
npm install
npm run build
```

- Installer: `src-tauri\target\release\bundle\nsis\Calm Inbox_0.1.0_x64-setup.exe`
  (installs for your Windows user only, no admin needed)
- The program itself: `src-tauri\target\release\calm-inbox.exe`

`npm run dev` runs it straight from the source while you change things.

## Set up

Give it the inbox address and the **desktop** token without typing them:

```
powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws
```

It asks for the token without showing it, so it never lands in PowerShell's history.

Then start Calm Inbox (or quit it from the tray and start it again). It reads the setup once
and deletes the file. If something in it cannot be used (an `http://` address other than the
local test server, a folder on a drive that is not there), the file is still deleted, since it
holds the token, and the footer and Settings say what was wrong. You can also type them in its Settings.

For the local test server, use `-Url http://127.0.0.1:8787`.

The notes service has its own address and **notes desktop** token:

```
powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://yyyy.lambda-url.us-east-1.on.aws -Folder "C:\Users\you\OneDrive\Notes"
```

`-Folder` is optional. Local test server: `-Url http://127.0.0.1:8790`. Either part can be set
up on its own.

## Keeping it safe

- **Tokens** are never kept in the window's own storage. Windows encrypts them for your Windows
  account and Calm Inbox keeps them in its settings folder (`inbox-token.bin`, `notes-token.bin`
  in `%APPDATA%\com.rajadi.lockdown.inbox`). Another Windows account, or someone with only the disk
  or a backup, cannot read them. Tokens saved by an older version move there by themselves at the
  next start.
- **Where it can connect:** only AWS (function URLs on `*.on.aws`, recordings on `*.amazonaws.com`)
  and the local test servers. If you ever put the inbox or notes behind a domain of your own, add
  it to `connect-src` (and, for notes, `media-src`) in `src-tauri/tauri.conf.json`.
- **What the page may ask of Windows:** dragging its window, and the widget's own commands. Note
  files can only be written or removed with Calm Inbox's own names (date, title and id, such as
  `2026-11-17 Groceries (2bd06921).md`), so a folder that also holds other files is safe.

Tested 18 Nov 2026 with the real app against the local servers: the setup files were read and
deleted, each token became an encrypted file, none of the 171 files of the window's storage held
a token, messages and recordings loaded, and after a restart the tokens were read back from
Windows. Settings saved the old way (token in the window's storage) moved over by themselves.

## Files

```
src/                   the window: index.html, style.css, app.js (messages, settings, tabs),
                       notes.js (the Notes tab)
src-tauri/src/lib.rs   tray, start with Windows, notifications, opening links, window position,
                       writing note files into the chosen folder
src-tauri/tauri.conf.json   window size, content security policy, installer settings
tools/set-inbox.ps1    one-time inbox setup without typing the token
tools/set-notes.ps1    one-time notes setup without typing the token
tools/make-icon.py     draws icon-source.png; npm run icons makes all the sizes
```

Tested 17 Nov 2026 against the local notes server and the Android 16 emulator:
- notes written, edited and deleted on the phone appeared, changed and disappeared;
- a voice note played to the end;
- with a folder set, the `.md` and `.m4a` files were written (the recording byte-identical to the
  phone's), renamed and removed as the phone changed.

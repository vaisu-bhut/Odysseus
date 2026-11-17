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
- **Keep on top** (pin button), **drag** it by the title bar, **only one copy** ever runs.

Notes tab:
- **Every note from the phone**, newest change first, with search. Notes are edited on the phone
  only; here they are read, copied and played. Edits and deletions on the phone show up here too.
- **Voice notes play** with a short-lived link: nothing is stored on the PC unless you ask.
- **Optional folder:** in Settings, give a folder (for example one inside OneDrive or Google
  Drive). Each note is then also kept there: text notes as `.md` files, voice notes as `.m4a` plus
  a `.md` with the caption. Names are `2026-11-17 Groceries (2bd0).md`. Renamed and deleted notes
  are renamed and deleted there too. Calm Inbox only ever writes plain file names into that one
  folder.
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
powershell -ExecutionPolicy Bypass -File tools\set-inbox.ps1 -Url https://xxxx.lambda-url.us-east-1.on.aws -Token <desktop token>
```

Then start Calm Inbox (or quit it from the tray and start it again). It reads the setup once
and deletes the file. You can also type them in its Settings.

For the local test server, use `-Url http://127.0.0.1:8787`.

The notes service has its own address and **notes desktop** token:

```
powershell -ExecutionPolicy Bypass -File tools\set-notes.ps1 -Url https://yyyy.lambda-url.us-east-1.on.aws -Token <notes desktop token> -Folder "C:\Users\you\OneDrive\Notes"
```

`-Folder` is optional. Local test server: `-Url http://127.0.0.1:8790`. Either part can be set
up on its own.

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

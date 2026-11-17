# Calm Inbox (Windows widget)

A small window in the bottom-right corner of the screen, above the taskbar, that shows what
the phone sent. Built with Tauri 2: it uses the browser engine already in Windows, so the app
is small and light enough to run all the time.

- **Starts with Windows** (switch in Settings) and lives in the tray. Left-click the tray icon to
  show or hide it; right-click for Show and Quit. Closing the window hides it to the tray.
- **Checks the inbox every 30 seconds**, and right away when you open it. New messages get a
  Windows notification and a mark until you have looked at the window.
- Each message: **Copy**, **Dismiss**, and web links that open in your browser. Messages that
  were written while the phone had no signal say when they were written and when they arrived.
- **Keep on top** (pin button), **drag** it by the title bar, **only one copy** ever runs.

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

## Files

```
src/                   the window: index.html, style.css, app.js (talks to the inbox)
src-tauri/src/lib.rs   tray, start with Windows, notifications, opening links, window position
src-tauri/tauri.conf.json   window size, content security policy, installer settings
tools/set-inbox.ps1    one-time setup without typing the token
tools/make-icon.py     draws icon-source.png; npm run icons makes all the sizes
```

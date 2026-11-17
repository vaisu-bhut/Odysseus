// Calm Inbox page. Checks the inbox every 30 seconds, shows what the phone sent, and lets you
// copy, open links from, or dismiss each message. Settings live in this window's local storage.
"use strict";

const invoke = (cmd, args) => window.__TAURI__.core.invoke(cmd, args);

const POLL_MS = 30000;
const OVERLAP_MS = 120000; // re-read the last two minutes each time, in case a message landed late
const KEEP = 200;          // messages kept on this PC
const URL_RE = /\bhttps?:\/\/[^\s<>"']+[^\s<>"'.,;:!?)\]]/gi;

// ------------------------------------------------------------------ storage

const store = {
  get(key, fallback) {
    try {
      const v = localStorage.getItem(key);
      return v === null ? fallback : JSON.parse(v);
    } catch {
      return fallback;
    }
  },
  set(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* storage full or blocked: keep running */ }
  },
};

let config = store.get("config", null);      // { url, token, notify }
let messages = store.get("messages", []);    // newest first
let cursor = store.get("cursor", "");
let loadedOnce = store.get("loadedOnce", false);
let unseen = new Set(store.get("unseen", []));
let pinned = store.get("pinned", false);
let polling = false;
let lastOk = 0;
let lastError = "";

const $ = (id) => document.getElementById(id);
const pad13 = (n) => String(Math.max(0, n)).padStart(13, "0");

// ------------------------------------------------------------------ inbox API

async function api(method, path) {
  const res = await fetch(config.url + path, {
    method,
    headers: { Authorization: "Bearer " + config.token },
    cache: "no-store",
  });
  let data = null;
  try { data = await res.json(); } catch { /* empty body */ }
  if (!res.ok) {
    const err = new Error((data && data.error) || "Error " + res.status);
    err.status = res.status;
    throw err;
  }
  return data;
}

async function poll() {
  if (!config || polling) return;
  polling = true;
  try {
    let after = cursor ? pad13(parseInt(cursor.slice(0, 13), 10) - OVERLAP_MS) : "";
    const known = new Set(messages.map((m) => m.key));
    const fresh = [];
    for (let page = 0; page < 20; page++) {
      const q = new URLSearchParams({ limit: "100" });
      if (after) q.set("after", after);
      const data = await api("GET", "/messages?" + q.toString());
      for (const m of data.messages) {
        if (!known.has(m.key)) {
          known.add(m.key);
          fresh.push(m);
        }
      }
      if (data.cursor && data.cursor > cursor) cursor = data.cursor;
      if (!data.more) break;
      after = data.cursor;
    }
    if (fresh.length) {
      messages = fresh.concat(messages).sort((a, b) => (a.key < b.key ? 1 : -1)).slice(0, KEEP);
      if (loadedOnce) {
        fresh.forEach((m) => unseen.add(m.key));
        announce(fresh);
      }
    }
    loadedOnce = true;
    lastOk = Date.now();
    lastError = "";
    save();
  } catch (e) {
    lastError =
      e.status === 401 ? "The inbox did not accept the token. Check Settings." :
      e.status === 403 ? "This token cannot read. Use the desktop token." :
      "Cannot reach the inbox right now. Trying again.";
  } finally {
    polling = false;
    render();
  }
}

async function dismiss(key) {
  try {
    await api("DELETE", "/messages/" + encodeURIComponent(key));
    messages = messages.filter((m) => m.key !== key);
    unseen.delete(key);
    save();
    render();
  } catch {
    lastError = "Could not dismiss that message. Try again.";
    render();
  }
}

function save() {
  store.set("messages", messages);
  store.set("cursor", cursor);
  store.set("loadedOnce", loadedOnce);
  store.set("unseen", [...unseen]);
  invoke("set_unread", { count: unseen.size }).catch(() => {});
}

function announce(fresh) {
  if (!config || config.notify === false) return;
  const shown = fresh.slice(-3);
  for (const m of shown) {
    invoke("notify", { title: "From your phone", body: m.text.slice(0, 200) }).catch(() => {});
  }
  if (fresh.length > shown.length) {
    invoke("notify", { title: "From your phone", body: `${fresh.length - shown.length} more in Calm Inbox` }).catch(() => {});
  }
}

// ------------------------------------------------------------------ rendering

function timeText(ms) {
  const d = new Date(ms);
  const today = new Date();
  const sameDay = d.toDateString() === today.toDateString();
  const time = d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  return sameDay ? time : d.toLocaleDateString([], { month: "short", day: "numeric" }) + ", " + time;
}

/** Message text as plain text nodes, with web links made clickable. Never parsed as HTML. */
function textWithLinks(text) {
  const frag = document.createDocumentFragment();
  let last = 0;
  for (const match of text.matchAll(URL_RE)) {
    if (match.index > last) frag.append(text.slice(last, match.index));
    const a = document.createElement("a");
    a.textContent = match[0];
    a.addEventListener("click", (ev) => {
      ev.preventDefault();
      invoke("open_url", { url: match[0] }).catch(() => {});
    });
    frag.append(a);
    last = match.index + match[0].length;
  }
  if (last < text.length) frag.append(text.slice(last));
  return frag;
}

async function copy(text, button) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    const area = document.createElement("textarea");
    area.value = text;
    document.body.append(area);
    area.select();
    document.execCommand("copy");
    area.remove();
  }
  button.textContent = "Copied";
  setTimeout(() => (button.textContent = "Copy"), 1500);
}

function render() {
  const list = $("list");
  list.replaceChildren();
  for (const m of messages) {
    const li = document.createElement("li");
    li.className = "item" + (unseen.has(m.key) ? " new" : "");

    const text = document.createElement("div");
    text.className = "text";
    text.append(textWithLinks(m.text));

    const meta = document.createElement("div");
    meta.className = "meta";
    const when = document.createElement("span");
    when.className = "when";
    // Written much earlier than it arrived (sent while the phone had no signal): say so.
    const late = m.receivedAt - m.createdAt > 5 * 60 * 1000;
    when.textContent = late ? `Written ${timeText(m.createdAt)}, arrived ${timeText(m.receivedAt)}` : timeText(m.receivedAt);

    const copyBtn = document.createElement("button");
    copyBtn.className = "link-btn";
    copyBtn.textContent = "Copy";
    copyBtn.addEventListener("click", () => copy(m.text, copyBtn));

    const dismissBtn = document.createElement("button");
    dismissBtn.className = "link-btn";
    dismissBtn.textContent = "Dismiss";
    dismissBtn.addEventListener("click", () => dismiss(m.key));

    meta.append(when, copyBtn, dismissBtn);
    li.append(text, meta);
    list.append(li);
  }
  $("empty").hidden = messages.length > 0 || !config;

  const count = $("count");
  count.hidden = unseen.size === 0;
  count.textContent = unseen.size + " new";

  const status = $("status");
  if (!config) {
    status.textContent = "Add the inbox address and desktop token in Settings.";
    status.className = "error";
  } else if (lastError) {
    status.textContent = lastError;
    status.className = "error";
  } else if (lastOk) {
    status.textContent = "Checked " + timeText(lastOk) + ". Checks every 30 seconds.";
    status.className = "";
  } else {
    status.textContent = "Checking...";
    status.className = "";
  }
  $("pin").setAttribute("aria-pressed", String(pinned));
}

// ------------------------------------------------------------------ settings

async function openSettings() {
  $("inbox").hidden = true;
  $("settings").hidden = false;
  $("url").value = config ? config.url : "";
  $("token").value = config ? config.token : "";
  $("notify").checked = !config || config.notify !== false;
  $("settings-msg").textContent = "";
  try { $("autostart").checked = await invoke("get_autostart"); } catch { /* leave as is */ }
  $("cancel").hidden = !config;
  $("url").focus();
}

function closeSettings() {
  $("settings").hidden = true;
  $("inbox").hidden = false;
}

function problemWith(url, token) {
  if (!url) return "Enter the inbox address.";
  const local = /^http:\/\/(127\.0\.0\.1|localhost):\d+$/.test(url);
  if (!url.startsWith("https://") && !local) return "The address must start with https://";
  if (!token) return "Enter the desktop token.";
  return "";
}

async function applySettings(url, token, notify, autostart) {
  url = url.trim().replace(/\/+$/, "");
  token = token.trim();
  const problem = problemWith(url, token);
  if (problem) return problem;
  const sameInbox = config && config.url === url;
  config = { url, token, notify };
  store.set("config", config);
  if (!sameInbox) {
    // A different inbox: start fresh.
    messages = [];
    cursor = "";
    loadedOnce = false;
    unseen = new Set();
    save();
  }
  if (autostart !== undefined) {
    try { await invoke("set_autostart", { enabled: autostart }); } catch { /* not fatal */ }
  }
  lastError = "";
  return "";
}

$("save").addEventListener("click", async () => {
  const problem = await applySettings($("url").value, $("token").value, $("notify").checked, $("autostart").checked);
  if (problem) {
    $("settings-msg").textContent = problem;
    return;
  }
  closeSettings();
  render();
  poll();
});
$("cancel").addEventListener("click", closeSettings);

// ------------------------------------------------------------------ header buttons

$("refresh").addEventListener("click", () => poll());
$("settings-btn").addEventListener("click", openSettings);
$("hide").addEventListener("click", () => invoke("hide_window").catch(() => {}));
$("pin").addEventListener("click", async () => {
  pinned = !pinned;
  store.set("pinned", pinned);
  try { await invoke("set_pinned", { pinned }); } catch { /* not fatal */ }
  render();
});

// Looking at the window counts as seeing the new messages.
window.addEventListener("focus", () => {
  if (unseen.size) {
    setTimeout(() => {
      unseen.clear();
      save();
      render();
    }, 4000);
  }
  poll();
});
document.addEventListener("visibilitychange", () => { if (!document.hidden) poll(); });

// ------------------------------------------------------------------ start

async function start() {
  // One-time setup file from tools\set-inbox.ps1, so the token never has to be typed.
  try {
    const setup = await invoke("take_setup_file");
    if (setup && setup.url && setup.token) {
      await applySettings(String(setup.url), String(setup.token), setup.notify !== false, undefined);
    }
  } catch { /* no setup file */ }

  render();
  try {
    const s = window.screen;
    await invoke("place_bottom_right", {
      left: s.availLeft || 0,
      top: s.availTop || 0,
      width: s.availWidth,
      height: s.availHeight,
    });
  } catch { /* the window still shows where Windows puts it */ }
  if (pinned) invoke("set_pinned", { pinned: true }).catch(() => {});
  if (!config) openSettings();
  poll();
  setInterval(poll, POLL_MS);
  setInterval(render, 60000); // keep "Checked ..." and dates fresh
}

start();

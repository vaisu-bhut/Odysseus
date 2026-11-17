// Calm Inbox, Notes tab: the notes written on the phone, text and voice, to read here (they are
// edited on the phone only). Checks the notes service every minute; plays recordings through
// short-lived links. If a folder is set in Settings, each note is also kept there as a file, so a
// OneDrive or Google Drive folder carries them to your other devices.
//
// Loaded before app.js; its functions use app.js's helpers ($, store, invoke, timeText,
// textWithLinks, copy, pad13), which exist by the time anything here runs.
"use strict";

const Notes = (() => {
  const POLL_MS = 60000;
  const OVERLAP_MS = 120000; // re-read the last two minutes each time, in case a change landed late

  let config = null; // { url, token, folder }
  let notes = {};    // id -> note
  let cursor = "";
  let files = {};    // id -> names of the files kept for it in the folder
  let retry = new Set(); // ids whose files could not be written last time
  let polling = false;
  let lastOk = 0;
  let lastError = "";
  let query = "";
  let audio = null;
  let playingId = "";
  let loadingId = "";   // asking for the recording's link
  let playRequest = 0;  // each Play or Stop gets a new number; a late answer for an old one is dropped
  const expanded = new Set();

  function init() {
    config = store.get("notesConfig", null);
    notes = store.get("notes", {});
    cursor = store.get("notesCursor", "");
    files = store.get("noteFiles", {});
    retry = new Set(store.get("noteFileRetry", []));
    $("notes-search").addEventListener("input", (ev) => {
      query = ev.target.value;
      render();
    });
    setInterval(poll, POLL_MS);
  }

  function save() {
    store.set("notes", notes);
    store.set("notesCursor", cursor);
    store.set("noteFiles", files);
    store.set("noteFileRetry", [...retry]);
  }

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

  // ------------------------------------------------------------------ syncing

  async function poll() {
    if (!config || polling) return;
    polling = true;
    try {
      let after = cursor ? pad13(parseInt(cursor.slice(0, 13), 10) - OVERLAP_MS) : "";
      const changed = [];
      for (let page = 0; page < 50; page++) {
        const q = new URLSearchParams({ limit: "200" });
        if (after) q.set("after", after);
        const data = await api("GET", "/notes?" + q.toString());
        for (const n of data.notes) {
          const known = notes[n.id];
          if (n.deleted) {
            if (known) {
              delete notes[n.id];
              expanded.delete(n.id);
              changed.push({ id: n.id, deleted: true });
            }
          } else if (!known || n.version > known.version) {
            notes[n.id] = n;
            changed.push(n);
          }
        }
        if (data.cursor && data.cursor > cursor) cursor = data.cursor;
        if (!data.more) break;
        after = data.cursor;
      }
      save();
      lastOk = Date.now();
      lastError = "";
      if (config.folder) {
        // Also the ones that could not be written last time (folder offline, file open elsewhere).
        const ids = new Set(changed.map((c) => c.id));
        for (const id of retry) if (!ids.has(id)) changed.push(notes[id] || { id, deleted: true });
        if (changed.length) await keepFiles(changed);
      }
    } catch (e) {
      lastError =
        e.status === 401 ? "The notes service did not accept the token. Check Settings." :
        e.status === 403 ? "This token cannot read notes. Use the notes desktop token." :
        "Cannot reach the notes service right now. Trying again.";
    } finally {
      polling = false;
      renderUnlessReading($("notes-list"), render);
      renderStatus();
    }
  }

  // ------------------------------------------------------------------ reading

  function title(n) {
    const line = n.text.split("\n").map((s) => s.trim()).find((s) => s);
    if (line) return line.length > 80 ? line.slice(0, 79).trimEnd() + "…" : line;
    return n.kind === "voice" ? "Voice note" : "Empty note";
  }

  function rest(n) {
    const lines = n.text.split("\n");
    const first = lines.findIndex((s) => s.trim());
    return first < 0 ? "" : lines.slice(first + 1).join("\n").trim();
  }

  function duration(ms) {
    const s = Math.max(0, Math.floor(ms / 1000));
    return Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0");
  }

  function matches(n, q) {
    const words = q.toLowerCase().split(/\s+/).filter(Boolean);
    const text = n.text.toLowerCase() + (n.kind === "voice" ? " voice" : "");
    return words.every((w) => text.includes(w));
  }

  function render() {
    const list = $("notes-list");
    list.replaceChildren();
    const all = Object.values(notes);
    const shown = all.filter((n) => matches(n, query)).sort((a, b) => b.updatedAt - a.updatedAt);
    for (const n of shown) {
      const li = document.createElement("li");
      li.className = "item note";

      const head = document.createElement("div");
      head.className = "note-title";
      head.textContent = title(n);
      li.append(head);

      if (n.kind === "voice") {
        const row = document.createElement("div");
        row.className = "voice";
        const play = document.createElement("button");
        play.className = "play";
        play.textContent = playingId === n.id ? "Stop" : loadingId === n.id ? "Loading..." : "Play";
        play.addEventListener("click", () => playOrStop(n));
        const len = document.createElement("span");
        len.textContent = "Voice note, " + duration(n.audio ? n.audio.durationMs : 0);
        row.append(play, len);
        li.append(row);
      }

      const body = rest(n);
      if (body) {
        const text = document.createElement("div");
        text.className = "text" + (expanded.has(n.id) ? "" : " clamp");
        text.append(textWithLinks(body));
        li.append(text);
      }

      const meta = document.createElement("div");
      meta.className = "meta";
      const when = document.createElement("span");
      when.className = "when";
      when.textContent = n.updatedAt - n.createdAt > 60000 ? "Edited " + timeText(n.updatedAt) : timeText(n.createdAt);
      meta.append(when);
      if (body.split("\n").length > 4 || body.length > 280) {
        const more = document.createElement("button");
        more.className = "link-btn";
        more.textContent = expanded.has(n.id) ? "Less" : "More";
        more.addEventListener("click", () => {
          if (expanded.has(n.id)) expanded.delete(n.id); else expanded.add(n.id);
          render();
        });
        meta.append(more);
      }
      if (n.text.trim()) {
        const copyBtn = document.createElement("button");
        copyBtn.className = "link-btn";
        copyBtn.textContent = "Copy";
        copyBtn.addEventListener("click", () => copy(n.text, copyBtn));
        meta.append(copyBtn);
      }
      li.append(meta);
      list.append(li);
    }
    const empty = $("notes-empty");
    empty.hidden = shown.length > 0 || !config;
    empty.textContent = all.length ? "No notes match." : "No notes yet. Notes written on the phone show up here.";
    $("notes-setup").hidden = !!config;
    $("notes-search").hidden = all.length === 0;
  }

  function statusLine() {
    if (!config) return { text: "Add the notes address and notes desktop token in Settings.", error: true };
    if (lastError) return { text: lastError, error: true };
    if (lastOk) return { text: `${Object.keys(notes).length} notes. Checked ${timeText(lastOk)}.`, error: false };
    return { text: "Checking...", error: false };
  }

  // ------------------------------------------------------------------ playing

  /** Stops whatever plays, and drops any recording still being asked for. */
  function stopAudio() {
    playRequest++;
    if (audio) {
      audio.pause();
      audio.removeAttribute("src");
      audio.load();
    }
    audio = null;
    playingId = "";
    loadingId = "";
  }

  // One recording at a time, and Stop always stops it: a double click, or Play on another note
  // while the first link is still coming, never leaves a second one playing out of reach.
  async function playOrStop(n) {
    if (playingId === n.id || loadingId === n.id) {
      stopAudio();
      render();
      return;
    }
    stopAudio();
    const mine = playRequest;
    loadingId = n.id;
    render();
    try {
      // A link that works for a few minutes; asked for each time, never stored.
      const data = await api("GET", `/notes/${encodeURIComponent(n.id)}/audio`);
      if (mine !== playRequest) return;
      const a = new Audio(data.url);
      audio = a;
      playingId = n.id;
      loadingId = "";
      a.addEventListener("ended", () => {
        if (audio !== a) return;
        stopAudio();
        render();
      });
      // The link ran out or the connection dropped part way: say so instead of showing Stop forever.
      a.addEventListener("error", () => {
        if (audio !== a) return;
        stopAudio();
        lastError = "The recording stopped playing. Press Play to try again.";
        render();
        renderStatus();
      });
      render();
      await a.play();
    } catch {
      if (mine !== playRequest) return;
      stopAudio();
      lastError = "Could not play that recording. Try again.";
      renderStatus();
    }
    render();
  }

  // ------------------------------------------------------------------ files in a folder

  const pad2 = (n) => String(n).padStart(2, "0");

  function safeName(s) {
    // Windows does not allow these in file names; trailing dots and spaces are dropped too.
    const clean = s.replace(/[\\/:*?"<>|\u0000-\u001f]/g, " ").replace(/\s+/g, " ").trim().replace(/[. ]+$/, "");
    return clean.slice(0, 60).trim() || "Note";
  }

  function baseName(n) {
    const d = new Date(n.createdAt);
    const day = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
    // The id's first characters keep two notes with the same title and day apart.
    return `${day} ${safeName(title(n))} (${n.id.replace(/[^A-Za-z0-9]/g, "").slice(0, 4)})`;
  }

  function markdown(n, audioName) {
    const d = new Date(n.createdAt);
    const written = `Written ${d.toLocaleDateString()} ${d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })} on the phone.`;
    if (n.kind === "voice") {
      // The caption's first line is already the heading; the rest follows it.
      const more = rest(n) ? rest(n) + "\n\n" : "";
      return `# ${title(n)}\n\n${more}Voice note, ${duration(n.audio ? n.audio.durationMs : 0)}: [${audioName}](<${audioName}>)\n\n${written}\n`;
    }
    return `${n.text.trim()}\n\n${written}\n`;
  }

  /** Sent as raw bytes: the name's length (4 bytes), the name (UTF-8), then the contents. */
  async function writeFile(name, bytes) {
    const nameBytes = new TextEncoder().encode(name);
    const body = new Uint8Array(4 + nameBytes.length + bytes.length);
    new DataView(body.buffer).setUint32(0, nameBytes.length);
    body.set(nameBytes, 4);
    body.set(bytes, 4 + nameBytes.length);
    await invoke("write_note_file", body);
  }

  async function removeFile(name) {
    await invoke("remove_note_file", { name });
  }

  async function fetchAudio(n) {
    const data = await api("GET", `/notes/${encodeURIComponent(n.id)}/audio`);
    const res = await fetch(data.url, { cache: "no-store" });
    if (!res.ok) throw new Error("Recording not available");
    return new Uint8Array(await res.arrayBuffer());
  }

  /** Brings the folder in line with these changes: new and edited notes written, deleted ones removed. */
  async function keepFiles(changed) {
    let failed = 0;
    let why = "";
    for (const c of changed) {
      const old = files[c.id] || [];
      try {
        if (c.deleted) {
          for (const name of old) await removeFile(name);
          delete files[c.id];
          continue;
        }
        const base = baseName(c);
        const names = [];
        if (c.kind === "voice") {
          const audioName = base + ".m4a";
          // A recording never changes once made, so it is fetched only once per name.
          if (!old.includes(audioName)) await writeFile(audioName, await fetchAudio(c));
          names.push(audioName);
          await writeFile(base + ".md", new TextEncoder().encode(markdown(c, audioName)));
        } else {
          await writeFile(base + ".md", new TextEncoder().encode(markdown(c)));
        }
        names.push(base + ".md");
        for (const name of old) if (!names.includes(name)) await removeFile(name);
        files[c.id] = names;
        retry.delete(c.id);
      } catch (e) {
        retry.add(c.id);
        failed++;
        why = why || String((e && e.message) || e);
      }
    }
    save();
    if (failed) lastError = `${failed} notes could not be saved to the folder (${why}). Trying again at the next check.`;
  }

  // ------------------------------------------------------------------ settings

  function fillSettings() {
    $("notes-url").value = config ? config.url : "";
    $("notes-token").value = config ? config.token : "";
    $("notes-folder").value = config && config.folder ? config.folder : "";
  }

  function problemWith(url, token) {
    if (!url && !token) return "";
    if (!url) return "Enter the notes address, or leave both notes fields empty.";
    const local = /^http:\/\/(127\.0\.0\.1|localhost):\d+$/.test(url);
    if (!url.startsWith("https://") && !local) return "The notes address must start with https://";
    if (!token) return "Enter the notes desktop token.";
    return "";
  }

  /** Returns a problem to show, or "". */
  async function applySettings(url, token, folder) {
    url = url.trim().replace(/\/+$/, "");
    token = token.trim();
    folder = folder.trim().replace(/^"|"$/g, "");
    const problem = problemWith(url, token);
    if (problem) return problem;
    if (!url) {
      // Both notes fields empty: the Notes tab is turned off. Files already in a folder stay.
      stopAudio();
      config = null;
      notes = {};
      cursor = "";
      files = {};
      retry = new Set();
      store.set("notesConfig", null);
      save();
      return "";
    }
    let saved = "";
    try {
      saved = await invoke("set_notes_folder", { folder });
    } catch (e) {
      return String(e);
    }
    const sameService = config && config.url === url;
    const sameFolder = config && (config.folder || "") === saved;
    config = { url, token, folder: saved };
    store.set("notesConfig", config);
    if (!sameService) {
      notes = {};
      cursor = "";
      files = {};
      retry = new Set();
      save();
    } else if (!sameFolder && saved) {
      // A new folder: write every note into it.
      files = {};
      retry = new Set();
      save();
      keepFiles(Object.values(notes)).then(() => {
        render();
        renderStatus();
      });
    }
    lastError = "";
    return "";
  }

  /** For checking both parts of Settings before anything is saved. */
  function problemWithTyped(url, token) {
    return problemWith(url.trim().replace(/\/+$/, ""), token.trim());
  }

  return { init, poll, render, statusLine, fillSettings, applySettings, problemWithTyped, hasConfig: () => !!config };
})();

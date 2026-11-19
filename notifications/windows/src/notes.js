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
  const API_TIMEOUT_MS = 20000; // a request that hangs gives up, so it never silences the checks
  const DOWNLOAD_TIMEOUT_MS = 5 * 60000; // a long recording on a slow line, but never forever
  const MAX_DOWNLOADS = 3; // recordings copied into the folder per check, so a new folder fills in gently
  const FIRST_RETRY_MS = 60000; // a note that could not be saved to the folder waits 1 minute,
  const LAST_RETRY_MS = 3600000; // then 2, 4, 8... and at most an hour

  let config = null; // { url, folder } stored; plus { token } in memory (Windows keeps it, see app.js)
  let ready = false; // the token is read from Windows at start; no check runs before that
  let notes = {};    // id -> note
  let cursor = "";
  let files = {};    // id -> names of the files kept for it in the folder
  let pending = new Set(); // ids whose files are still to be written, renamed or removed
  let backoff = {};  // id -> { tries, next, why }: ids that failed, not tried again before `next`
  let generation = 0; // goes up with each change of Settings; work started before it stops
  let polling = false;
  let keeping = false; // folder work running (see keepFiles)
  let lastOk = 0;
  let lastError = "";
  let notesUnsaved = false; // the last save of the notes did not fit in this window's storage
  let filesUnsaved = false; // same for the list of files and what is still to do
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
    files = store.get("noteFiles", {}) || {};
    // Older versions kept only the ones that failed, as "noteFileRetry".
    pending = new Set(store.get("notePending", store.get("noteFileRetry", [])));
    backoff = store.get("noteFileBackoff", {}) || {};
    $("notes-search").addEventListener("input", (ev) => {
      query = ev.target.value;
      render();
    });
    setInterval(poll, POLL_MS);
  }

  // The folder's to-do list first, then the notes, then the cursor, each only once the one before
  // it fitted: after a restart the cursor never points past changes that were not kept.
  function save() {
    notesUnsaved = !(saveFiles() && store.set("notes", notes) && store.set("notesCursor", cursor));
  }

  function saveFiles() {
    filesUnsaved = !(
      store.set("noteFiles", files) &&
      store.set("notePending", [...pending]) &&
      store.set("noteFileBackoff", backoff)
    );
    return !filesUnsaved;
  }

  async function api(method, path) {
    const res = await fetch(config.url + path, {
      method,
      headers: { Authorization: "Bearer " + config.token },
      cache: "no-store",
      signal: AbortSignal.timeout(API_TIMEOUT_MS),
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

  /** What of the notes settings is kept in this window's storage: everything but the token. */
  const storedConfig = (c) => (c ? { url: c.url, folder: c.folder } : null);

  /**
   * Reads the notes token from Windows. A token left in this window's storage by an older version
   * is moved to Windows once and removed from the storage.
   */
  async function loadToken() {
    if (config && config.token) {
      try {
        await secrets.set("notes-token", config.token);
        store.set("notesConfig", storedConfig(config));
      } catch { /* keep using it from memory; the next save of Settings tries again */ }
    } else if (config) {
      config.token = await secrets.get("notes-token");
    }
    ready = true;
  }

  async function poll() {
    if (!config || polling || !ready) return;
    polling = true;
    const gen = generation;
    let ok = false;
    try {
      let after = cursor ? pad13(parseInt(cursor.slice(0, 13), 10) - OVERLAP_MS) : "";
      let next = cursor;
      const got = new Map(); // id -> its newest copy in this check
      for (let page = 0; page < 50; page++) {
        const q = new URLSearchParams({ limit: "200" });
        if (after) q.set("after", after);
        const data = await api("GET", "/notes?" + q.toString());
        if (gen !== generation) return; // Settings changed meanwhile: this answer is for the old ones
        for (const n of data.notes) got.set(n.id, n);
        if (data.cursor && data.cursor > next) next = data.cursor;
        if (!data.more) break;
        after = data.cursor;
      }
      // From here nothing waits: the changes, the folder work they need, and the cursor past them
      // are taken in and saved together, so quitting at any moment loses none of them.
      for (const n of got.values()) {
        const known = notes[n.id];
        if (n.deleted) {
          if (known) {
            delete notes[n.id];
            expanded.delete(n.id);
            markPending(n.id);
          }
        } else if (!known || n.version > known.version) {
          notes[n.id] = n;
          markPending(n.id);
        }
      }
      cursor = next;
      save();
      lastOk = Date.now();
      lastError = "";
      ok = true;
    } catch (e) {
      if (gen === generation) {
        lastError =
          e.status === 401 ? "The notes service did not accept the token. Check Settings." :
          e.status === 403 ? "This token cannot read notes. Use the notes desktop token." :
          "Cannot reach the notes service right now. Trying again.";
      }
    } finally {
      polling = false;
      renderUnlessReading($("notes-list"), render);
      renderStatus();
      if (gen !== generation) poll(); // Settings changed during this check: check with the new ones
      else if (ok) keepFiles(gen); // not waited for: a recording can take minutes
    }
  }

  function markPending(id) {
    if (!config.folder) return;
    pending.add(id);
    delete backoff[id]; // a new change is tried at once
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
    if (notesUnsaved || filesUnsaved) {
      return { text: "Storage is full on this PC. The newest note changes are not kept here, so they are fetched again after a restart.", error: true };
    }
    const failed = Object.values(backoff);
    if (failed.length) {
      const count = failed.length === 1 ? "1 note" : failed.length + " notes";
      const why = String(failed[failed.length - 1].why || "").replace(/\.$/, "");
      const soonest = Math.max(Date.now(), Math.min(...failed.map((f) => f.next)));
      return { text: `${count} could not be saved to the folder${why ? ` (${why})` : ""}. Next try after ${timeText(soonest)}.`, error: true };
    }
    if (lastOk) {
      const left = config.folder && pending.size ? `, ${pending.size} not in the folder yet` : "";
      return { text: `${Object.keys(notes).length} notes${left}. Checked ${timeText(lastOk)}.`, error: false };
    }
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
  const encoder = new TextEncoder();
  const TITLE_BYTES = 120; // the title's part of a file name, in UTF-8 bytes (lib.rs allows 200 in all)

  // Half of an emoji's pair, as a cut can leave it: it has no UTF-8 form, so no file can have it.
  const LONE_SURROGATES = /[\ud800-\udbff](?![\udc00-\udfff])|(?<![\ud800-\udbff])[\udc00-\udfff]/g;

  function safeName(s) {
    // Windows does not allow these in file names, and lib.rs refuses every control character
    // (U+007F to U+009F as well); trailing dots and spaces are dropped too.
    const clean = s
      .replace(LONE_SURROGATES, "")
      .replace(/[\\/:*?"<>|\u0000-\u001f\u007f-\u009f]/g, " ")
      .replace(/\s+/g, " ")
      .trim()
      .replace(/[. ]+$/, "");
    // Cut by UTF-8 bytes, as lib.rs counts them, a whole character at a time (an emoji is two
    // UTF-16 units and four bytes).
    let cut = "";
    let bytes = 0;
    for (const ch of clean) {
      const cp = ch.codePointAt(0);
      bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytes > TITLE_BYTES) break;
      cut += ch;
    }
    return cut.trim() || "Note";
  }

  /** The rules write_note_file in lib.rs checks, so a name it would refuse is caught before any work. */
  function validFileName(name) {
    return (
      name.length > 0 &&
      encoder.encode(name).length <= 200 &&
      (name.endsWith(".md") || name.endsWith(".m4a")) &&
      !name.startsWith(".") &&
      !/[\u0000-\u001f\u007f-\u009f\\/:*?"<>|]/.test(name) &&
      name.replace(LONE_SURROGATES, "") === name
    );
  }

  // Windows sees "Groceries.md" and "groceries.md" as one file.
  const sameName = (a, b) => a.toUpperCase() === b.toUpperCase();

  function baseName(n) {
    const d = new Date(n.createdAt);
    const day = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
    // The id's first 8 characters keep two notes with the same title and day apart (every
    // recording without a caption is "Voice note").
    return `${day} ${safeName(title(n))} (${n.id.replace(/[^A-Za-z0-9]/g, "").slice(0, 8)})`;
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
    const nameBytes = encoder.encode(name);
    const body = new Uint8Array(4 + nameBytes.length + bytes.length);
    new DataView(body.buffer).setUint32(0, nameBytes.length);
    body.set(nameBytes, 4);
    body.set(bytes, 4 + nameBytes.length);
    await invoke("write_note_file", body);
  }

  async function removeFile(name) {
    // A name kept by an older version can hold half an emoji pair. Its file was written with
    // U+FFFD in that place (the only way it goes out as UTF-8), so that is the name to remove.
    await invoke("remove_note_file", { name: name.replace(LONE_SURROGATES, "\ufffd") });
  }

  async function fetchAudio(n, gen) {
    const data = await api("GET", `/notes/${encodeURIComponent(n.id)}/audio`);
    if (gen !== generation) throw new Error("Settings changed.");
    const res = await fetch(data.url, { cache: "no-store", signal: AbortSignal.timeout(DOWNLOAD_TIMEOUT_MS) });
    if (!res.ok) throw new Error("Recording not available");
    return new Uint8Array(await res.arrayBuffer());
  }

  // files[id] follows every file written, so one written before a failure (and the note then
  // renamed again) is still known, and removed once it is not needed.
  function remember(id, name) {
    files[id] = (files[id] || []).filter((n) => !sameName(n, name)).concat(name);
  }

  // 1 minute, then 2, 4, 8... up to an hour: one stuck note never costs a download every minute.
  function retryLater(id, e) {
    const tries = (backoff[id] ? backoff[id].tries : 0) + 1;
    const wait = Math.min(LAST_RETRY_MS, FIRST_RETRY_MS * 2 ** (tries - 1));
    backoff[id] = { tries, next: Date.now() + wait, why: String((e && e.message) || e) };
  }

  /**
   * Brings the folder in line with the notes in `pending`: new and edited notes written, deleted
   * ones removed. Runs after a check, outside it, so a slow recording never holds up the next
   * check; it stops at its next step when Settings change.
   */
  async function keepFiles(gen) {
    if (keeping || !config || !config.folder) return;
    keeping = true;
    let downloads = 0;
    try {
      for (const id of [...pending]) {
        if (gen !== generation) return;
        const wait = backoff[id];
        if (wait && Date.now() < wait.next) continue;
        const note = notes[id]; // missing: deleted on the phone
        try {
          const old = files[id] || [];
          let md = "";
          let audioName = "";
          if (note) {
            const base = baseName(note);
            md = base + ".md";
            // A change of capitals only keeps the recording's file: to Windows it is the same name.
            if (note.kind === "voice") audioName = old.find((o) => sameName(o, base + ".m4a")) || base + ".m4a";
          }
          const names = [md, audioName].filter(Boolean);
          if (!names.every(validFileName)) throw new Error("Bad file name.");
          const download = audioName !== "" && !old.includes(audioName);
          if (download && downloads >= MAX_DOWNLOADS) continue; // the next check carries on
          if (note) {
            // The .md first: it fails at once when the folder is not there, before any download.
            await writeFile(md, encoder.encode(markdown(note, audioName)));
            if (gen !== generation) return;
            remember(id, md);
            if (download) {
              downloads++;
              const bytes = await fetchAudio(note, gen);
              if (gen !== generation) return;
              await writeFile(audioName, bytes);
              if (gen !== generation) return;
              remember(id, audioName);
            }
          }
          for (const name of old) {
            if (names.some((n) => sameName(n, name))) continue; // the same file, maybe new capitals
            await removeFile(name);
            if (gen !== generation) return;
          }
          if (note) files[id] = names; else delete files[id];
          // Done, unless a newer change came in meanwhile: that one is still to do.
          if (notes[id] === note) {
            pending.delete(id);
            delete backoff[id];
          }
        } catch (e) {
          if (gen !== generation) return;
          if (notes[id] === note) retryLater(id, e);
        }
        saveFiles();
      }
    } finally {
      keeping = false;
      renderStatus();
      if (gen !== generation) keepFiles(generation); // Settings changed: carry on with the new ones
    }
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
    try {
      await secrets.set("notes-token", url ? token : "");
    } catch (e) {
      return "Could not keep the notes token safely: " + String(e);
    }
    if (!url) {
      // Both notes fields empty: the Notes tab is turned off. Files already in a folder stay.
      stopAudio();
      config = null;
      generation++;
      notes = {};
      cursor = "";
      files = {};
      pending = new Set();
      backoff = {};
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
    // A check or folder work still running from before stops at its next step and drops what it got.
    generation++;
    store.set("notesConfig", storedConfig(config));
    if (!sameService) {
      notes = {};
      cursor = "";
      files = {};
      pending = new Set();
      backoff = {};
      save();
    } else if (!sameFolder) {
      // A new folder (or none): the next checks write every note into it, the same way as any
      // change. Files in the old folder stay.
      files = {};
      pending = new Set(saved ? Object.keys(notes) : []);
      backoff = {};
      save();
    }
    lastError = "";
    return "";
  }

  /** For checking both parts of Settings before anything is saved. */
  function problemWithTyped(url, token) {
    return problemWith(url.trim().replace(/\/+$/, ""), token.trim());
  }

  return { init, loadToken, poll, render, statusLine, fillSettings, applySettings, problemWithTyped, hasConfig: () => !!config };
})();

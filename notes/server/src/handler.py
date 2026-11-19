"""Notes API for the calm phone.

The phone writes notes: text, or a voice recording with an optional caption. The PC (Calm Inbox)
reads them. Notes are edited on the phone only, so the phone's version number decides: a note is
stored only when its version is newer than the one the server has. Retries and late arrivals are
therefore harmless.

Recordings never pass through this function. The phone asks for an upload link and sends the
file straight to storage (S3 in AWS); the PC asks for a short-lived link to play it.

Routes (JSON)                                              token scope
    GET    /health                -> {"ok": true}             none
    PUT    /notes/{id}            store a note (newer version wins)    write  (phone)
    POST   /notes/{id}/audio      a link to upload its recording       write  (phone)
    GET    /notes?after=&limit=   notes changed after a cursor         read   (PC; the phone to restore)
    GET    /notes/{id}/audio      a short-lived link to play it        read

Every route except /health needs "Authorization: Bearer <token>". Only SHA-256 hashes of the
tokens are kept, in the TOKENS setting: {"<hash>": {"device": "phone", "scopes": [...]}}.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import time
from typing import Any, Callable

MAX_TEXT = 20000
# 20,000 characters of emoji or non-English text are up to 80 KB of UTF-8.
MAX_BODY = 128 * 1024
MAX_AUDIO_BYTES = 25 * 1024 * 1024
MAX_AUDIO_MS = 60 * 60 * 1000
AUDIO_TYPE = "audio/mp4"
TOMBSTONE_DAYS = 90       # a deleted note is remembered this long, so every PC hears about it
DEFAULT_LIMIT = 100
MAX_LIMIT = 200
MAX_VERSION = 2**31 - 1
ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
# A cursor from this API, or just a time (13-digit ms): the PC re-reads the last minutes that way.
CURSOR_RE = re.compile(r"^\d{13}(_[A-Za-z0-9-]{8,64})?$")
NOTE_RE = re.compile(r"^/notes/([A-Za-z0-9-]{8,64})$")
AUDIO_RE = re.compile(r"^/notes/([A-Za-z0-9-]{8,64})/audio$")


def audio_key(note_id: str) -> str:
    return f"audio/{note_id}.m4a"


class App:
    """Request handling, independent of where it runs."""

    def __init__(self, store, blobs, tokens: dict[str, dict], clock: Callable[[], float] = time.time):
        self.store = store
        self.blobs = blobs
        self.tokens = tokens
        self.clock = clock

    def handle(self, event: dict) -> dict:
        try:
            method = (event.get("requestContext", {}).get("http", {}).get("method") or "GET").upper()
            path = event.get("rawPath") or "/"
            if method == "OPTIONS":
                return _response(204, None)
            if method == "GET" and path == "/health":
                return _response(200, {"ok": True})

            caller = self._caller(event)
            if caller is None:
                return _error(401, "Missing or unknown token.")

            if path == "/notes":
                return self._list(event, caller) if method == "GET" else _error(405, "Method not allowed.")
            match = NOTE_RE.match(path)
            if match:
                return self._put(event, match.group(1), caller) if method == "PUT" else _error(405, "Method not allowed.")
            match = AUDIO_RE.match(path)
            if match:
                if method == "POST":
                    return self._upload_link(event, match.group(1), caller)
                if method == "GET":
                    return self._play_link(event, match.group(1), caller)
                return _error(405, "Method not allowed.")
            return _error(404, "Not found.")
        except Exception as exc:  # never leak a stack trace to the caller
            print(json.dumps({"level": "error", "error": type(exc).__name__, "detail": str(exc)}))
            return _error(500, "Something went wrong on the server.")

    # ------------------------------------------------------------------ writing (phone)

    def _put(self, event: dict, note_id: str, caller: dict) -> dict:
        if "write" not in caller["scopes"]:
            return _error(403, "This token cannot write notes.")
        body, problem = _json_body(event)
        if problem:
            return problem
        kind = body.get("kind")
        text = body.get("text", "")
        version = body.get("version")
        deleted = body.get("deleted", False)
        audio = body.get("audio")
        if kind not in ("text", "voice"):
            return _error(400, 'kind must be "text" or "voice".')
        if not isinstance(text, str) or len(text) > MAX_TEXT:
            return _error(400, f"text must be at most {MAX_TEXT} characters.")
        if not _valid_int(version, 1, MAX_VERSION):
            return _error(400, "version must be a whole number from 1.")
        for field in ("createdAt", "updatedAt"):
            if not _valid_int(body.get(field), 1, 10**14):
                return _error(400, f"{field} must be a time in milliseconds.")
        if not isinstance(deleted, bool):
            return _error(400, "deleted must be true or false.")
        if kind == "text" and not deleted and not text.strip():
            return _error(400, "A text note needs some text.")

        existing = self.store.get(note_id)
        if existing and existing.get("version", 0) >= version:
            # A repeat, or an older version arriving late: the server already has as new or newer.
            if existing.get("deleted"):
                # The phone sends its tombstone again when an upload finished after the delete, so
                # the late recording goes now. Deleting a recording that is not there is harmless.
                self.blobs.delete(audio_key(note_id))
            return _response(200, {"note": _public(existing)})
        if existing and existing.get("kind") != kind:
            return _error(400, "A note cannot change from text to voice or back.")

        stored_audio = None
        if kind == "voice" and not deleted:
            if not isinstance(audio, dict):
                return _error(400, "A voice note needs its recording: upload it, then send the note.")
            duration = audio.get("durationMs")
            if not _valid_int(duration, 0, MAX_AUDIO_MS):
                return _error(400, "durationMs must be the recording's length in milliseconds (at most an hour).")
            key = audio_key(note_id)
            size = self.blobs.size(key)
            if size is None:
                return _error(409, "The recording has not arrived yet. Upload it, then send the note again.")
            if size > MAX_AUDIO_BYTES:
                self.blobs.delete(key)
                return _error(400, "The recording is too large (at most 25 MB).")
            stored_audio = {"key": key, "durationMs": duration, "size": size}
        elif audio is not None and not deleted:
            return _error(400, "Only voice notes have a recording.")

        now_ms = int(self.clock() * 1000)
        item = {
            "id": note_id,
            "kind": kind,
            "text": "" if deleted else text,
            "createdAt": body["createdAt"],
            "updatedAt": body["updatedAt"],
            "version": version,
            "deleted": deleted,
            "receivedAt": now_ms,
            # Its place in the change feed: the time the server got this version.
            "changed": f"{now_ms:013d}_{note_id}",
        }
        if stored_audio:
            item["audio"] = stored_audio
        if deleted:
            item["expiresAt"] = now_ms // 1000 + TOMBSTONE_DAYS * 86400
        stored, written = self.store.put_if_newer(item)
        if stored.get("deleted"):
            # The recording goes with the note. Decided by what is stored, not by this write: a
            # retried write that had already landed reports "not written".
            self.blobs.delete(audio_key(note_id))
        return _response(201 if written and not existing else 200, {"note": _public(stored)})

    def _upload_link(self, event: dict, note_id: str, caller: dict) -> dict:
        if "write" not in caller["scopes"]:
            return _error(403, "This token cannot write notes.")
        body, problem = _json_body(event)
        if problem:
            return problem
        if body.get("type", AUDIO_TYPE) != AUDIO_TYPE:
            return _error(400, f"Recordings must be {AUDIO_TYPE} (.m4a).")
        if not _valid_int(body.get("size"), 1, MAX_AUDIO_BYTES):
            return _error(400, "size must be the file size in bytes (at most 25 MB).")
        existing = self.store.get(note_id)
        if existing and existing.get("deleted"):
            return _error(409, "That note was deleted.")
        key = audio_key(note_id)
        size = body["size"]
        return _response(200, {
            "key": key,
            # Signed for exactly this many bytes: storage refuses an upload of any other length.
            "uploadUrl": self.blobs.upload_url(key, AUDIO_TYPE, size, _base_url(event)),
            "headers": {"Content-Type": AUDIO_TYPE, "Content-Length": str(size)},
            "expiresIn": self.blobs.UPLOAD_SECONDS,
        })

    # ------------------------------------------------------------------ reading (PC, restore)

    def _list(self, event: dict, caller: dict) -> dict:
        if "read" not in caller["scopes"]:
            return _error(403, "This token cannot read notes.")
        params = event.get("queryStringParameters") or {}
        after = params.get("after") or ""
        if after and not CURSOR_RE.match(after):
            return _error(400, "after must be a cursor returned by this API.")
        try:
            limit = max(1, min(MAX_LIMIT, int(params.get("limit") or DEFAULT_LIMIT)))
        except ValueError:
            return _error(400, "limit must be a number.")
        items, more = self.store.changed_after(after, limit)
        now = int(self.clock())
        # DynamoDB removes expired tombstones lazily (up to two days late), so filter here too.
        live = [i for i in items if not (i.get("expiresAt") and int(i["expiresAt"]) <= now)]
        cursor = items[-1]["changed"] if items else after
        return _response(200, {"notes": [_public(i) for i in live], "cursor": cursor, "more": more})

    def _play_link(self, event: dict, note_id: str, caller: dict) -> dict:
        if "read" not in caller["scopes"]:
            return _error(403, "This token cannot read notes.")
        note = self.store.get(note_id)
        if not note or note.get("deleted") or not note.get("audio"):
            return _error(404, "No recording for that note.")
        return _response(200, {
            "url": self.blobs.download_url(note["audio"]["key"], _base_url(event)),
            "type": AUDIO_TYPE,
            "expiresIn": self.blobs.DOWNLOAD_SECONDS,
        })

    # ------------------------------------------------------------------ shared

    def _caller(self, event: dict) -> dict | None:
        headers = {k.lower(): v for k, v in (event.get("headers") or {}).items()}
        auth = headers.get("authorization", "")
        if not auth.lower().startswith("bearer "):
            return None
        token = auth[7:].strip()
        if not token:
            return None
        entry = self.tokens.get(hashlib.sha256(token.encode("utf-8")).hexdigest())
        if not entry:
            return None
        return {"device": str(entry.get("device", "unknown")), "scopes": set(entry.get("scopes", []))}


# ---------------------------------------------------------------------- helpers


def _valid_int(value, low: int, high: int) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and low <= value <= high


def _public(item: dict) -> dict:
    out = {
        "id": item["id"],
        "kind": item["kind"],
        "text": item.get("text", ""),
        "createdAt": int(item["createdAt"]),
        "updatedAt": int(item["updatedAt"]),
        "version": int(item["version"]),
        "deleted": bool(item.get("deleted", False)),
        "receivedAt": int(item["receivedAt"]),
    }
    if item.get("audio"):
        out["audio"] = {"durationMs": int(item["audio"]["durationMs"]), "size": int(item["audio"]["size"])}
    return out


def _base_url(event: dict) -> str:
    """The address the caller used, for storage that serves its own links (the local test server)."""
    headers = {k.lower(): v for k, v in (event.get("headers") or {}).items()}
    host = headers.get("host", "")
    proto = headers.get("x-forwarded-proto", "http")
    return f"{proto}://{host}" if host else ""


def _json_body(event: dict) -> tuple[dict, dict | None]:
    raw = event.get("body") or ""
    if event.get("isBase64Encoded"):
        try:
            raw = base64.b64decode(raw).decode("utf-8")
        except Exception:
            return {}, _error(400, "Body is not valid text.")
    if len(raw.encode("utf-8")) > MAX_BODY:
        return {}, _error(413, "Note is too large.")
    try:
        body = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        return {}, _error(400, "Body must be JSON.")
    if not isinstance(body, dict):
        return {}, _error(400, "Body must be a JSON object.")
    return body, None


def _response(status: int, body: Any) -> dict:
    out = {"statusCode": status, "headers": {"content-type": "application/json", "cache-control": "no-store"}}
    out["body"] = "" if body is None else json.dumps(body)
    return out


def _error(status: int, message: str) -> dict:
    return _response(status, {"error": message})


# ---------------------------------------------------------------------- Lambda entry

_app: App | None = None


def lambda_handler(event, context):  # noqa: ARG001 (AWS signature)
    global _app
    if _app is None:
        from blobs import S3Blobs
        from store import DynamoStore

        _app = App(
            store=DynamoStore(os.environ["TABLE_NAME"]),
            blobs=S3Blobs(os.environ["BUCKET"]),
            tokens=json.loads(os.environ.get("TOKENS", "{}")),
        )
    return _app.handle(event)

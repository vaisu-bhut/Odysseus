"""Inbox API for the calm phone.

Two directions through one small API:
  phone -> PC   notes written on the phone, shown by the Calm Inbox widget
  world -> phone   messages from Gmail, Slack and others (delivered by the messages service),
                   read by the phone, which can reply; replies go back the same way

One AWS Lambda function behind a function URL, one DynamoDB table. The same code also runs on
a PC through local_server.py for testing.

Routes (all JSON)                                            token scope
    GET    /health                      -> {"ok": true}          none
  phone -> PC
    POST   /messages                    store a note             send     (phone)
    GET    /messages?after=&limit=      notes after a cursor     read     (PC)
    DELETE /messages/{key}              dismiss a note           manage   (PC)
  world -> phone
    POST   /deliver                     message for the phone    deliver  (messages service)
    GET    /incoming?after=&limit=      messages for the phone   inbox    (phone)
    POST   /replies                     reply to one of them     reply    (phone)
    GET    /replies?after=&limit=       the phone's replies      reply    (phone)
    GET    /replies/pending             replies to send          outbox   (messages service)
    POST   /replies/{key}/result        sent or failed           outbox   (messages service)

Every route except /health needs "Authorization: Bearer <token>". Tokens are never stored,
only their SHA-256 hashes, in the TOKENS setting: {"<hash>": {"device": "phone", "scopes": [...]}}.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import time
from typing import Any, Callable

from store import INBOX, OUTBOX, PHONE, REPLIES

MAX_TEXT = 2000
# 2,000 characters of emoji or non-English text are up to 8 KB of UTF-8, plus sender, chat and
# a 2 KB reply reference: 16 KB leaves room for all of it.
MAX_BODY = 16 * 1024
MAX_REF = 2048
DEFAULT_LIMIT = 50
MAX_LIMIT = 100
MAX_REPLY_ATTEMPTS = 5
ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
KEY_RE = re.compile(r"^\d{13}_[A-Za-z0-9-]{8,64}$")
CURSOR_RE = re.compile(r"^\d{13}(_[A-Za-z0-9-]{8,64})?$")
PLATFORM_RE = re.compile(r"^[a-z][a-z0-9-]{1,15}$")
RESULT_RE = re.compile(r"^/replies/(\d{13}_[A-Za-z0-9-]{8,64})/result$")


class App:
    """Request handling, independent of where it runs."""

    def __init__(self, store, tokens: dict[str, dict], ttl_days: int = 30, clock: Callable[[], float] = time.time):
        self.store = store
        self.tokens = tokens
        self.ttl_days = ttl_days
        self.clock = clock

    # ------------------------------------------------------------------ entry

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

            route = (method, path)
            if route == ("POST", "/messages"):
                return self._send(event, caller)
            if route == ("GET", "/messages"):
                return self._list(event, caller)
            if method == "DELETE" and path.startswith("/messages/"):
                return self._delete(path[len("/messages/"):], caller)
            if route == ("POST", "/deliver"):
                return self._deliver(event, caller)
            if route == ("GET", "/incoming"):
                return self._incoming(event, caller)
            if route == ("POST", "/replies"):
                return self._reply(event, caller)
            if route == ("GET", "/replies"):
                return self._replies(event, caller)
            if route == ("GET", "/replies/pending"):
                return self._pending(caller)
            match = RESULT_RE.match(path)
            if match and method == "POST":
                return self._result(event, match.group(1), caller)
            if path in ("/messages", "/deliver", "/incoming", "/replies") or path.startswith(("/messages/", "/replies/")):
                return _error(405, "Method not allowed.")
            return _error(404, "Not found.")
        except Exception as exc:  # never leak a stack trace to the caller
            print(json.dumps({"level": "error", "error": type(exc).__name__, "detail": str(exc)}))
            return _error(500, "Something went wrong on the server.")

    # ------------------------------------------------------------------ phone -> PC

    def _send(self, event: dict, caller: dict) -> dict:
        if "send" not in caller["scopes"]:
            return _error(403, "This token cannot send messages.")
        body, problem = _json_body(event)
        if problem:
            return problem
        msg_id = body.get("id")
        text = body.get("text")
        created_at = body.get("createdAt")
        if not _valid_id(msg_id):
            return _error(400, "id must be 8-64 letters, digits or dashes.")
        problem = _text_problem(text)
        if problem:
            return _error(400, problem)
        if not _valid_time(created_at):
            return _error(400, "createdAt must be a time in milliseconds.")

        now_ms = self._now_ms()
        # The key uses the time the server received the message, not the phone's clock, so a
        # message queued offline for hours still sorts after everything the PC has already seen.
        item = {
            "key": f"{now_ms:013d}_{msg_id}",
            "id": msg_id,
            "text": text,
            "createdAt": created_at,
            "receivedAt": now_ms,
            "device": caller["device"],
            "expiresAt": self._expires(now_ms),
        }
        # The phone retries until it hears back, so the same id can arrive twice. The first one wins.
        stored, created = self.store.put_once(item, INBOX)
        return _response(201 if created else 200, {"message": _public_note(stored)})

    def _list(self, event: dict, caller: dict) -> dict:
        if "read" not in caller["scopes"]:
            return _error(403, "This token cannot read messages.")
        page, problem = self._page(event, INBOX)
        if problem:
            return problem
        items, cursor, more = page
        return _response(200, {"messages": [_public_note(i) for i in items], "cursor": cursor, "more": more})

    def _delete(self, key: str, caller: dict) -> dict:
        if "manage" not in caller["scopes"]:
            return _error(403, "This token cannot dismiss messages.")
        if not KEY_RE.match(key):
            return _error(400, "Unknown message key.")
        self.store.delete(key, INBOX)
        return _response(200, {"deleted": key})

    # ------------------------------------------------------------------ world -> phone

    def _deliver(self, event: dict, caller: dict) -> dict:
        if "deliver" not in caller["scopes"]:
            return _error(403, "This token cannot deliver messages.")
        body, problem = _json_body(event)
        if problem:
            return problem
        msg_id = body.get("id")
        platform = body.get("platform")
        priority = body.get("priority")
        ref = body.get("ref")
        url = body.get("url")
        if not _valid_id(msg_id):
            return _error(400, "id must be 8-64 letters, digits or dashes.")
        if not isinstance(platform, str) or not PLATFORM_RE.match(platform):
            return _error(400, "platform must be a short lowercase name.")
        for field in ("sender", "chat"):
            value = body.get(field)
            if not isinstance(value, str) or len(value) > 200 or (field == "sender" and not value.strip()):
                return _error(400, f"{field} must be text of at most 200 characters.")
        problem = _text_problem(body.get("text"))
        if problem:
            return _error(400, problem)
        if not _valid_time(body.get("sentAt")):
            return _error(400, "sentAt must be a time in milliseconds.")
        if priority not in ("now", "later"):
            return _error(400, 'priority must be "now" or "later".')
        if ref is not None and (not isinstance(ref, dict) or len(json.dumps(ref)) > MAX_REF):
            return _error(400, "ref must be a small JSON object.")
        if url is not None and (not isinstance(url, str) or not url.startswith("https://") or len(url) > 500):
            return _error(400, "url must be an https:// link.")

        now_ms = self._now_ms()
        item = {
            "key": f"{now_ms:013d}_{msg_id}",
            "id": msg_id,
            "platform": platform,
            "chat": body["chat"],
            "sender": body["sender"],
            "text": body["text"],
            "sentAt": body["sentAt"],
            "receivedAt": now_ms,
            "priority": priority,
            "expiresAt": self._expires(now_ms),
        }
        if ref:
            item["ref"] = ref
        if url:
            item["url"] = url
        # Connectors may see the same message twice (Slack retries, overlapping Gmail checks).
        stored, created = self.store.put_once(item, PHONE)
        return _response(201 if created else 200, {"message": _public_incoming(stored)})

    def _incoming(self, event: dict, caller: dict) -> dict:
        if "inbox" not in caller["scopes"]:
            return _error(403, "This token cannot read the phone's messages.")
        page, problem = self._page(event, PHONE)
        if problem:
            return problem
        items, cursor, more = page
        return _response(200, {"messages": [_public_incoming(i) for i in items], "cursor": cursor, "more": more})

    def _reply(self, event: dict, caller: dict) -> dict:
        if "reply" not in caller["scopes"]:
            return _error(403, "This token cannot reply.")
        body, problem = _json_body(event)
        if problem:
            return problem
        reply_id = body.get("id")
        message_key = body.get("messageKey")
        text = body.get("text")
        if not _valid_id(reply_id):
            return _error(400, "id must be 8-64 letters, digits or dashes.")
        if not isinstance(message_key, str) or not KEY_RE.match(message_key):
            return _error(400, "messageKey must be the key of a message on the phone.")
        problem = _text_problem(text)
        if problem:
            return _error(400, problem)
        original = self.store.get(message_key, PHONE)
        if not original or self._expired(original):
            return _error(404, "That message is no longer in the inbox.")
        if not original.get("ref"):
            return _error(400, "This message cannot be answered from the phone.")

        now_ms = self._now_ms()
        item = {
            "key": f"{now_ms:013d}_{reply_id}",
            "id": reply_id,
            "messageKey": message_key,
            "platform": original["platform"],
            "chat": original.get("chat", ""),
            "ref": original["ref"],
            "text": text,
            "status": "pending",
            "attempts": 0,
            "createdAt": now_ms,
            "expiresAt": self._expires(now_ms),
        }
        stored, created = self.store.put_once(item, REPLIES)
        if stored.get("status") == "pending":
            # Also on a repeat: if the first attempt stopped between the two writes, this fixes it.
            self.store.save({"key": stored["key"], "expiresAt": stored["expiresAt"]}, OUTBOX)
        return _response(201 if created else 200, {"reply": _public_reply(stored)})

    def _replies(self, event: dict, caller: dict) -> dict:
        if "reply" not in caller["scopes"]:
            return _error(403, "This token cannot read replies.")
        page, problem = self._page(event, REPLIES)
        if problem:
            return problem
        items, cursor, more = page
        return _response(200, {"replies": [_public_reply(i) for i in items], "cursor": cursor, "more": more})

    def _pending(self, caller: dict) -> dict:
        if "outbox" not in caller["scopes"]:
            return _error(403, "This token cannot collect replies.")
        pointers, _ = self.store.list_after("", MAX_LIMIT, OUTBOX)
        pending = []
        for pointer in pointers:
            reply = self.store.get(pointer["key"], REPLIES)
            if not reply or reply.get("status") != "pending" or self._expired(reply):
                self.store.delete(pointer["key"], OUTBOX)  # settled or gone: tidy up
                continue
            pending.append(reply)
            if len(pending) >= 25:
                break
        return _response(200, {"replies": [_outbox_reply(i) for i in pending]})

    def _result(self, event: dict, key: str, caller: dict) -> dict:
        if "outbox" not in caller["scopes"]:
            return _error(403, "This token cannot report on replies.")
        body, problem = _json_body(event)
        if problem:
            return problem
        error = str(body.get("error") or "")[:300]
        # Written only if the reply is still as it was read: two overlapping checks can report on
        # the same reply. A report that lost the race is applied again to the fresh copy, so a
        # late "try again" can never turn a sent reply back into a waiting one, and "sent" always
        # lands even when a "try again" got in first.
        for _ in range(3):
            reply = self.store.get(key, REPLIES)
            if not reply:
                return _error(404, "Unknown reply.")
            if reply.get("status") != "pending":
                return _response(200, {"reply": _public_reply(reply)})  # already settled; reporting twice is harmless
            attempts = reply.get("attempts", 0)
            if body.get("ok") is True:
                reply.update(status="sent", error="", doneAt=self._now_ms())
            elif body.get("retry") is True and attempts + 1 < MAX_REPLY_ATTEMPTS:
                reply.update(attempts=attempts + 1, error=error)
            else:
                reply.update(status="failed", error=error or "Could not be sent.", doneAt=self._now_ms(),
                             attempts=attempts + 1)
            if self.store.save_if_unchanged(reply, REPLIES, "pending", attempts):
                if reply["status"] != "pending":
                    self.store.delete(key, OUTBOX)
                return _response(200, {"reply": _public_reply(reply)})
        current = self.store.get(key, REPLIES)
        return _response(200, {"reply": _public_reply(current)}) if current else _error(404, "Unknown reply.")

    # ------------------------------------------------------------------ shared

    def _page(self, event: dict, box: str):
        params = event.get("queryStringParameters") or {}
        after = params.get("after") or ""
        if after and not CURSOR_RE.match(after):
            return None, _error(400, "after must be a cursor returned by this API.")
        try:
            limit = int(params.get("limit") or DEFAULT_LIMIT)
        except ValueError:
            return None, _error(400, "limit must be a number.")
        limit = max(1, min(MAX_LIMIT, limit))
        items, more = self.store.list_after(after, limit, box)
        # DynamoDB removes expired items lazily (up to two days late), so filter here too.
        live = [i for i in items if not self._expired(i)]
        cursor = items[-1]["key"] if items else after
        return (live, cursor, more), None

    def _now_ms(self) -> int:
        return int(self.clock() * 1000)

    def _expires(self, now_ms: int) -> int:
        return now_ms // 1000 + self.ttl_days * 86400

    def _expired(self, item: dict) -> bool:
        return int(item.get("expiresAt", self.clock() + 1)) <= int(self.clock())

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


def _valid_id(value) -> bool:
    return isinstance(value, str) and bool(ID_RE.match(value))


def _valid_time(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value > 0


def _text_problem(text) -> str | None:
    if not isinstance(text, str) or not text.strip():
        return "text must not be empty."
    if len(text) > MAX_TEXT:
        return f"text must be at most {MAX_TEXT} characters."
    return None


def _public_note(item: dict) -> dict:
    return {
        "key": item["key"],
        "id": item["id"],
        "text": item["text"],
        "createdAt": int(item["createdAt"]),
        "receivedAt": int(item["receivedAt"]),
        "device": item.get("device", "unknown"),
    }


def _public_incoming(item: dict) -> dict:
    """What the phone sees. The reply reference stays on the server."""
    out = {
        "key": item["key"],
        "id": item["id"],
        "platform": item["platform"],
        "chat": item.get("chat", ""),
        "sender": item["sender"],
        "text": item["text"],
        "sentAt": int(item["sentAt"]),
        "receivedAt": int(item["receivedAt"]),
        "priority": item.get("priority", "later"),
        "canReply": bool(item.get("ref")),
    }
    if item.get("url"):
        out["url"] = item["url"]
    return out


def _public_reply(item: dict) -> dict:
    out = {
        "key": item["key"],
        "id": item["id"],
        "messageKey": item["messageKey"],
        "platform": item.get("platform", ""),
        "text": item["text"],
        "status": item.get("status", "pending"),
        "createdAt": int(item["createdAt"]),
    }
    if item.get("error"):
        out["error"] = item["error"]
    if item.get("doneAt"):
        out["doneAt"] = int(item["doneAt"])
    return out


def _outbox_reply(item: dict) -> dict:
    """What the messages service needs to send a reply."""
    return {**_public_reply(item), "ref": item.get("ref", {}), "chat": item.get("chat", ""), "attempts": item.get("attempts", 0)}


def _json_body(event: dict) -> tuple[dict, dict | None]:
    raw = event.get("body") or ""
    if event.get("isBase64Encoded"):
        try:
            raw = base64.b64decode(raw).decode("utf-8")
        except Exception:
            return {}, _error(400, "Body is not valid text.")
    if len(raw.encode("utf-8")) > MAX_BODY:
        return {}, _error(413, "Message is too large.")
    try:
        body = json.loads(raw)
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
        from store import DynamoStore

        _app = App(
            store=DynamoStore(os.environ["TABLE_NAME"]),
            tokens=json.loads(os.environ.get("TOKENS", "{}")),
            ttl_days=int(os.environ.get("TTL_DAYS", "30")),
        )
    return _app.handle(event)

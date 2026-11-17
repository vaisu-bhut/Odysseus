"""Inbox API for the calm phone.

The phone's Notifications app sends short messages here; the PC widget reads them.
One AWS Lambda function behind a function URL, one DynamoDB table. The same code also
runs on a PC through local_server.py for testing.

Routes (all JSON):
    GET    /health                -> {"ok": true}                          no token needed
    POST   /messages              -> store a message                       scope "send"
    GET    /messages?after=&limit= -> messages received after a cursor     scope "read"
    DELETE /messages/{key}        -> dismiss one message                   scope "manage"

Every other request needs "Authorization: Bearer <token>". Tokens are never stored, only
their SHA-256 hashes, in the TOKENS setting: {"<hash>": {"device": "phone", "scopes": ["send"]}}.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import time
from typing import Any, Callable

MAX_TEXT = 2000
MAX_BODY = 8 * 1024
DEFAULT_LIMIT = 50
MAX_LIMIT = 100
ID_RE = re.compile(r"^[A-Za-z0-9-]{8,64}$")
KEY_RE = re.compile(r"^\d{13}_[A-Za-z0-9-]{8,64}$")
CURSOR_RE = re.compile(r"^\d{13}(_[A-Za-z0-9-]{8,64})?$")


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

            if path == "/messages" and method == "POST":
                return self._send(event, caller)
            if path == "/messages" and method == "GET":
                return self._list(event, caller)
            if path.startswith("/messages/") and method == "DELETE":
                return self._delete(path[len("/messages/"):], caller)
            if path in ("/messages",) or path.startswith("/messages/"):
                return _error(405, "Method not allowed.")
            return _error(404, "Not found.")
        except Exception as exc:  # never leak a stack trace to the caller
            print(json.dumps({"level": "error", "error": type(exc).__name__, "detail": str(exc)}))
            return _error(500, "Something went wrong on the server.")

    # ------------------------------------------------------------------ routes

    def _send(self, event: dict, caller: dict) -> dict:
        if "send" not in caller["scopes"]:
            return _error(403, "This token cannot send messages.")
        body, problem = _json_body(event)
        if problem:
            return problem
        msg_id = body.get("id")
        text = body.get("text")
        created_at = body.get("createdAt")
        if not isinstance(msg_id, str) or not ID_RE.match(msg_id):
            return _error(400, "id must be 8-64 letters, digits or dashes.")
        if not isinstance(text, str) or not text.strip():
            return _error(400, "text must not be empty.")
        if len(text) > MAX_TEXT:
            return _error(400, f"text must be at most {MAX_TEXT} characters.")
        if not isinstance(created_at, int) or isinstance(created_at, bool) or created_at <= 0:
            return _error(400, "createdAt must be a time in milliseconds.")

        now_ms = int(self.clock() * 1000)
        # The key uses the time the server received the message, not the phone's clock, so a
        # message queued offline for hours still sorts after everything the PC has already seen.
        item = {
            "key": f"{now_ms:013d}_{msg_id}",
            "id": msg_id,
            "text": text,
            "createdAt": created_at,
            "receivedAt": now_ms,
            "device": caller["device"],
            "expiresAt": now_ms // 1000 + self.ttl_days * 86400,
        }
        # The phone retries until it hears back, so the same id can arrive twice. The first one wins.
        stored, created = self.store.put_once(item)
        return _response(201 if created else 200, {"message": _public(stored)})

    def _list(self, event: dict, caller: dict) -> dict:
        if "read" not in caller["scopes"]:
            return _error(403, "This token cannot read messages.")
        params = event.get("queryStringParameters") or {}
        after = params.get("after") or ""
        if after and not CURSOR_RE.match(after):
            return _error(400, "after must be a cursor returned by this API.")
        try:
            limit = int(params.get("limit") or DEFAULT_LIMIT)
        except ValueError:
            return _error(400, "limit must be a number.")
        limit = max(1, min(MAX_LIMIT, limit))
        now_s = int(self.clock())
        items, more = self.store.list_after(after, limit)
        # DynamoDB removes expired items lazily (up to two days late), so filter here too.
        live = [i for i in items if int(i.get("expiresAt", now_s + 1)) > now_s]
        cursor = items[-1]["key"] if items else after
        return _response(200, {"messages": [_public(i) for i in live], "cursor": cursor, "more": more})

    def _delete(self, key: str, caller: dict) -> dict:
        if "manage" not in caller["scopes"]:
            return _error(403, "This token cannot dismiss messages.")
        if not KEY_RE.match(key):
            return _error(400, "Unknown message key.")
        self.store.delete(key)
        return _response(200, {"deleted": key})

    # ------------------------------------------------------------------ auth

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


def _public(item: dict) -> dict:
    return {
        "key": item["key"],
        "id": item["id"],
        "text": item["text"],
        "createdAt": int(item["createdAt"]),
        "receivedAt": int(item["receivedAt"]),
        "device": item.get("device", "unknown"),
    }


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

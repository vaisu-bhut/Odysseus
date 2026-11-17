"""Test wiring: the real inbox API (from notifications/server) running in-process, so these tests
cover the messages service and the inbox together. Also used by local_server.py's --fake mode."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "src")
INBOX_SRC = os.path.join(HERE, "..", "..", "notifications", "server", "src")
sys.path.insert(0, SRC)
if INBOX_SRC not in sys.path:
    sys.path.append(INBOX_SRC)

import net  # noqa: E402


def _load_inbox_handler():
    spec = importlib.util.spec_from_file_location("inbox_handler", os.path.join(INBOX_SRC, "handler.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


inbox_handler = _load_inbox_handler()
from store import FileStore  # noqa: E402  (the inbox's store)

PHONE_TOKEN = "phone-token-for-messages-tests"
SERVICE_TOKEN = "service-token-for-messages-tests"
TOKENS = {
    hashlib.sha256(PHONE_TOKEN.encode()).hexdigest(): {"device": "phone", "scopes": ["send", "inbox", "reply"]},
    hashlib.sha256(SERVICE_TOKEN.encode()).hexdigest(): {"device": "messages", "scopes": ["deliver", "outbox"]},
}


def new_inbox(clock=None):
    kwargs = {"clock": clock} if clock else {}
    return inbox_handler.App(FileStore(None), TOKENS, **kwargs)


def call(app, method, path, token, body=None, query=None):
    r = app.handle({
        "rawPath": path,
        "requestContext": {"http": {"method": method}},
        "headers": {"Authorization": f"Bearer {token}"},
        "queryStringParameters": query,
        # The same encoding as net.request: plain UTF-8, so the inbox's size limit is tested for real.
        "body": json.dumps(body, ensure_ascii=False) if body is not None else "",
    })
    data = json.loads(r["body"]) if r["body"] else None
    if r["statusCode"] >= 400:
        raise net.HttpError(r["statusCode"], data)
    return data


class InProcessInbox:
    """Same interface as inbox.InboxClient, calling the inbox App directly."""

    def __init__(self, app, token=SERVICE_TOKEN):
        self.app = app
        self.token = token
        self.down = False

    def deliver(self, message):
        if self.down:
            raise net.HttpError(0, None, "inbox down")
        return call(self.app, "POST", "/deliver", self.token, message)

    def pending_replies(self):
        return call(self.app, "GET", "/replies/pending", self.token)["replies"]

    def report(self, key, ok, error="", retry=False):
        call(self.app, "POST", f"/replies/{key}/result", self.token, {"ok": ok, "error": error, "retry": retry})


def phone_messages(app):
    return call(app, "GET", "/incoming", PHONE_TOKEN)["messages"]


def phone_reply(app, message_key, text, reply_id="reply-0000001"):
    return call(app, "POST", "/replies", PHONE_TOKEN, {"id": reply_id, "messageKey": message_key, "text": text})["reply"]


def phone_replies(app):
    return call(app, "GET", "/replies", PHONE_TOKEN)["replies"]

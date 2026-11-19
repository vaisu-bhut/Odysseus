"""Stand-ins for Slack and Gmail, for tests and for running everything on a PC without real
accounts. Not part of the Lambda bundle."""

from __future__ import annotations

import base64
import json
import os
import threading
import time
from email import message_from_bytes
from email.policy import default as default_policy

import net


class FakeSlackApi:
    def __init__(self, names: dict | None = None, me: str = "UME", sent_path: str | None = None,
                 names_path: str | None = None):
        self.names = names or {}
        self.me = me
        self.sent: list[dict] = []
        self.posts: list[dict] = []  # what the conversations hold: who posted what, when
        self.sent_path = sent_path
        self.names_path = names_path  # re-read on every lookup, so the simulator can add people

    def _name(self, key: str) -> str:
        if self.names_path and os.path.exists(self.names_path):
            with open(self.names_path, encoding="utf-8") as f:
                self.names = json.load(f)
        return self.names.get(key, key)

    def my_user_id(self) -> str:
        return self.me

    def user_name(self, user_id: str) -> str:
        return self._name(user_id)

    def channel_name(self, channel_id: str) -> str:
        return self._name(channel_id)

    def post(self, channel: str, text: str, thread_ts: str | None = None):
        if channel == "FAIL":
            return False, "channel_not_found", False
        if channel == "BUSY":
            return False, "ratelimited", True
        self.sent.append({"channel": channel, "text": text, "thread_ts": thread_ts})
        self.posts.append({"channel": channel, "thread_ts": thread_ts, "text": text, "user": self.me, "ts": time.time()})
        if self.sent_path:
            _append(self.sent_path, {"platform": "slack", "channel": channel, "thread_ts": thread_ts, "text": text})
        return True, "", False

    def find_post(self, me: str, channel: str, text: str, thread_ts: str | None = None, since: float = 0.0) -> bool:
        return any(p["channel"] == channel and p["thread_ts"] == thread_ts and p["user"] == me
                   and p["ts"] >= since and p["text"] == text for p in self.posts)


class FakeGmailApi:
    """A mailbox kept in a JSON file: {"address", "historyId", "messages": [...], "sent": [...]}."""

    def __init__(self, path: str | None = None, address: str = "me@example.com"):
        self.path = path
        self.lock = threading.Lock()
        self.box = {"address": address, "historyId": 100, "messages": [], "sent": []}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                self.box = json.load(f)

    def _reload(self):
        if self.path and os.path.exists(self.path):
            with open(self.path, encoding="utf-8") as f:
                self.box = json.load(f)

    def _save(self):
        if self.path:
            with open(self.path, "w", encoding="utf-8") as f:
                json.dump(self.box, f, indent=1)

    def add(self, sender: str, subject: str, body: str, labels: list[str] | None = None,
            extra_headers: dict | None = None) -> str:
        with self.lock:
            self._reload()
            self.box["historyId"] += 1
            n = len(self.box["messages"]) + 1
            message_id = f"{0x18c0000000000000 + n:x}"
            # Message-IDs are unique worldwide; the mailbox's own address keeps two stand-ins apart.
            headers = {"From": sender, "Subject": subject, "Message-ID": f"<m{n}.{self.box['address']}>",
                       **(extra_headers or {})}
            self.box["messages"].append({
                "id": message_id,
                "threadId": "t" + message_id,
                "historyId": self.box["historyId"],
                "labelIds": ["INBOX"] + (labels or ["CATEGORY_PERSONAL"]),
                "snippet": body[:160],
                "internalDate": str(int(time.time() * 1000)),
                "payload": {"headers": [{"name": k, "value": v} for k, v in headers.items()]},
            })
            self._save()
            return message_id

    def profile(self) -> dict:
        with self.lock:
            self._reload()
            return {"emailAddress": self.box["address"], "historyId": str(self.box["historyId"])}

    def send_as(self) -> list[str]:
        """The address and any aliases, as Gmail's "send mail as" list (box["aliases"])."""
        with self.lock:
            self._reload()
            return [self.box["address"], *self.box.get("aliases", [])]

    def inbox_since(self, after_seconds: int) -> list[str]:
        with self.lock:
            self._reload()
            return [m["id"] for m in self.box["messages"]
                    if "INBOX" in m["labelIds"] and not m.get("deleted") and int(m["internalDate"]) // 1000 > after_seconds]

    def find_message(self, message_id: str):
        """Like a search for rfc822msgid: received and sent mail with this Message-ID."""
        with self.lock:
            self._reload()
            for m in self.box["messages"]:
                headers = {h["name"].lower(): h["value"] for h in m["payload"]["headers"]}
                if headers.get("message-id") == message_id and not m.get("deleted"):
                    return {"id": m["id"], "threadId": m["threadId"]}
            for n, sent in enumerate(self.box["sent"]):
                if sent.get("messageId") == message_id:
                    return {"id": f"sent{n}", "threadId": sent.get("threadId", "")}
            return None

    def new_message_ids(self, start_history_id: str):
        with self.lock:
            self._reload()
            start = int(start_history_id)
            found = [(m["id"], str(m["historyId"])) for m in self.box["messages"] if m["historyId"] > start]
            return found, str(self.box["historyId"])

    def get_message(self, message_id: str) -> dict:
        with self.lock:
            self._reload()
            found = next((m for m in self.box["messages"] if m["id"] == message_id and not m.get("deleted")), None)
            if found is None:
                raise net.HttpError(404, {"error": {"message": "Requested entity was not found."}})
            return found

    def delete(self, message_id: str) -> None:
        """Like deleting a mail in Gmail: it stays in the history but can no longer be read."""
        with self.lock:
            self._reload()
            for m in self.box["messages"]:
                if m["id"] == message_id:
                    m["deleted"] = True
            self._save()

    def send(self, raw: str, thread_id: str):
        email = message_from_bytes(base64.urlsafe_b64decode(raw), policy=default_policy)
        record = {
            "threadId": thread_id,
            "from": email["From"],
            "to": email["To"],
            "subject": email["Subject"],
            "inReplyTo": email["In-Reply-To"],
            "references": email["References"],
            "messageId": email["Message-ID"],
            "text": email.get_content().strip(),
        }
        with self.lock:
            self._reload()
            self.box["sent"].append(record)
            self._save()
        return True, "", False


def fake_gmail_path(folder: str, label: str = "main") -> str:
    """Where a stand-in Gmail account keeps its mailbox: fake-gmail.json for the main one."""
    return os.path.join(folder, "fake-gmail.json" if label == "main" else f"fake-gmail-{label}.json")


def fake_gmail_address(label: str = "main") -> str:
    return "me@example.com" if label == "main" else f"me.{label}@example.com"


def _append(path: str, record: dict) -> None:
    items = []
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            items = json.load(f)
    items.append(record)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(items, f, indent=1)

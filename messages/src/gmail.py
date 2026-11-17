"""Gmail: checked on a schedule through the Gmail API. Only what changed since the last check is
read (history.list), and only the headers and the preview line of each new mail. Replies are
sent in the same thread."""

from __future__ import annotations

import base64
import html
import json
import re
import time
from email.message import EmailMessage
from email.utils import getaddresses, parseaddr

import net

TOKEN_URL = "https://oauth2.googleapis.com/token"
API = "https://gmail.googleapis.com/gmail/v1/users/me/"
HEADERS = ["From", "Subject", "Message-ID", "Reply-To", "List-Unsubscribe", "List-Id", "Precedence", "References"]
# Several Gmail accounts can be connected. The first one is "main"; the others get a short
# label of your choice ("work", "school"), used in secret names and message ids.
MAIN_ACCOUNT = "main"
ACCOUNT_RE = re.compile(r"^[a-z0-9]{1,16}$")
# The inbox keeps a reply reference of up to 2,048 characters of JSON; stay under it.
MAX_REF = 1900


class HistoryGone(Exception):
    """Gmail only keeps change history for about a week; after that we start again from now."""


class GmailApi:
    def __init__(self, client_id: str, client_secret: str, refresh_token: str):
        self.client_id = client_id
        self.client_secret = client_secret
        self.refresh_token = refresh_token
        self._token = ""
        self._expires = 0.0

    def _headers(self) -> dict:
        if time.time() > self._expires - 60:
            reply = net.request("POST", TOKEN_URL, form={
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "refresh_token": self.refresh_token,
                "grant_type": "refresh_token",
            })
            self._token = reply["access_token"]
            self._expires = time.time() + int(reply.get("expires_in", 3600))
        return {"Authorization": f"Bearer {self._token}"}

    def profile(self) -> dict:
        return net.request("GET", API + "profile", headers=self._headers())

    def new_message_ids(self, start_history_id: str) -> tuple[list[tuple[str, str]], str]:
        """Mail added to the inbox since start_history_id, oldest first, as (message id, history id
        of that change), and the history id to continue from once all of it is handled."""
        found: list[tuple[str, str]] = []
        seen: set[str] = set()
        latest = start_history_id
        page = ""
        while True:
            url = f"{API}history?startHistoryId={start_history_id}&historyTypes=messageAdded&labelId=INBOX&maxResults=100"
            if page:
                url += "&pageToken=" + page
            try:
                reply = net.request("GET", url, headers=self._headers())
            except net.HttpError as exc:
                if exc.status == 404:
                    raise HistoryGone() from None
                raise
            for record in reply.get("history", []) or []:
                for added in record.get("messagesAdded", []) or []:
                    msg = added.get("message", {})
                    labels = msg.get("labelIds", [])
                    if "INBOX" in labels and "SENT" not in labels and "DRAFT" not in labels and msg.get("id") not in seen:
                        seen.add(msg["id"])
                        found.append((msg["id"], str(record.get("id", ""))))
            latest = reply.get("historyId", latest)
            page = reply.get("nextPageToken", "")
            if not page:
                return found, str(latest)

    def get_message(self, message_id: str) -> dict:
        query = "&".join("metadataHeaders=" + h for h in HEADERS)
        return net.request("GET", f"{API}messages/{message_id}?format=metadata&{query}", headers=self._headers())

    def send(self, raw: str, thread_id: str) -> tuple[bool, str, bool]:
        """Returns (ok, error, temporary)."""
        try:
            net.request("POST", API + "messages/send", headers=self._headers(), json_body={"raw": raw, "threadId": thread_id})
            return True, "", False
        except net.HttpError as exc:
            detail = exc.body.get("error", {}).get("message", "") if isinstance(exc.body, dict) else ""
            return False, (detail or str(exc))[:300], exc.temporary


# ---------------------------------------------------------------------- parsing


def headers_of(message: dict) -> dict:
    return {h["name"].lower(): h["value"] for h in message.get("payload", {}).get("headers", [])}


def is_bulk(headers: dict) -> bool:
    precedence = headers.get("precedence", "").lower()
    return bool(headers.get("list-unsubscribe") or headers.get("list-id")) or precedence in ("bulk", "list", "junk")


def sender_of(headers: dict) -> tuple[str, str]:
    """(display name or address, address)."""
    name, address = parseaddr(headers.get("from", ""))
    return (name or address or "Unknown sender"), address


def summary(headers: dict, snippet: str) -> str:
    subject = headers.get("subject", "").strip() or "(no subject)"
    preview = html.unescape(snippet or "").strip()
    return f"{subject}\n{preview}" if preview else subject


def reply_ref(message: dict, headers: dict, account: str = MAIN_ACCOUNT) -> dict:
    """What is needed later to answer in the same thread. Stays on the server, never on the phone.

    Long mail threads carry a References header that can run to several kilobytes. Only the
    first and the most recent ids are kept (what RFC 5322 suggests when shortening it), so the
    reference always fits in the inbox; Gmail threads the reply by threadId and In-Reply-To."""
    reply_to = headers.get("reply-to") or headers.get("from", "")
    addresses = [a for _, a in getaddresses([reply_to]) if a]
    ref = {
        "threadId": message.get("threadId", "")[:100],
        "messageId": headers.get("message-id", "")[:300],
        "references": "",
        "to": (addresses[0] if addresses else "")[:320],
        "subject": headers.get("subject", ""),
    }
    if account != MAIN_ACCOUNT:
        ref["account"] = account
    ids = headers.get("references", "").split()
    while ids:
        ref["references"] = " ".join(ids)
        if len(json.dumps(ref)) <= MAX_REF:
            break
        # Drop the second-oldest id: keep the first one (the thread's start) and the latest ones.
        ids = ids[:1] + ids[2:] if len(ids) > 2 else ids[1:]
    else:
        ref["references"] = ""
    # A subject this long is rare; Gmail may then start a new thread, but the reply still arrives.
    while len(json.dumps(ref)) > MAX_REF and ref["subject"]:
        ref["subject"] = ref["subject"][: len(ref["subject"]) * 3 // 4]
    return ref


def build_reply(ref: dict, text: str, from_address: str) -> str:
    """The reply as base64url-encoded email, the form Gmail's send API takes."""
    msg = EmailMessage()
    msg["To"] = ref["to"]
    if from_address:
        msg["From"] = from_address
    subject = ref.get("subject", "")
    msg["Subject"] = subject if re.match(r"(?i)^re:", subject) else ("Re: " + subject).strip()
    if ref.get("messageId"):
        msg["In-Reply-To"] = ref["messageId"]
        msg["References"] = (ref.get("references", "") + " " + ref["messageId"]).strip()
    msg.set_content(text)
    return base64.urlsafe_b64encode(msg.as_bytes()).decode("ascii")

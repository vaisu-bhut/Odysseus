"""Gmail: checked on a schedule through the Gmail API. Only what changed since the last check is
read (history.list), and only the headers and the preview line of each new mail. Replies are
sent in the same thread."""

from __future__ import annotations

import base64
import html
import re
import time
from email.message import EmailMessage
from email.utils import getaddresses, parseaddr

import net

TOKEN_URL = "https://oauth2.googleapis.com/token"
API = "https://gmail.googleapis.com/gmail/v1/users/me/"
HEADERS = ["From", "Subject", "Message-ID", "Reply-To", "List-Unsubscribe", "List-Id", "Precedence", "References"]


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

    def new_message_ids(self, start_history_id: str) -> tuple[list[str], str]:
        """Ids of mail added to the inbox since start_history_id, and the history id to continue from."""
        ids: list[str] = []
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
                    if "INBOX" in labels and "SENT" not in labels and "DRAFT" not in labels and msg.get("id") not in ids:
                        ids.append(msg["id"])
            latest = reply.get("historyId", latest)
            page = reply.get("nextPageToken", "")
            if not page:
                return ids, str(latest)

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


def reply_ref(message: dict, headers: dict) -> dict:
    """What is needed later to answer in the same thread. Stays on the server, never on the phone."""
    reply_to = headers.get("reply-to") or headers.get("from", "")
    addresses = [a for _, a in getaddresses([reply_to]) if a]
    return {
        "threadId": message.get("threadId", ""),
        "messageId": headers.get("message-id", ""),
        "references": headers.get("references", ""),
        "to": addresses[0] if addresses else "",
        "subject": headers.get("subject", ""),
    }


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

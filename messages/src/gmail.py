"""Gmail: checked on a schedule through the Gmail API. Only what changed since the last check is
read (history.list), and only the headers and the preview line of each new mail. Replies are
sent in the same thread."""

from __future__ import annotations

import base64
import hashlib
import html
import json
import re
import time
import urllib.parse
from email.message import EmailMessage
from email.utils import getaddresses, parseaddr

import net

TOKEN_URL = "https://oauth2.googleapis.com/token"
API = "https://gmail.googleapis.com/gmail/v1/users/me/"
HEADERS = ["From", "Subject", "Message-ID", "Reply-To", "To", "Cc", "Delivered-To", "List-Unsubscribe", "List-Id",
           "Precedence", "References"]
# Several Gmail accounts can be connected. The first one is "main"; the others get a short
# label of your choice ("work", "school"), used in secret names and message ids.
MAIN_ACCOUNT = "main"
ACCOUNT_RE = re.compile(r"^[a-z0-9]{1,16}$")
# The inbox keeps a reply reference of up to 2,048 characters of JSON; stay under it.
MAX_REF = 1900
# A long thread's References header can hold thousands of ids. At most the first one and the
# latest ones are looked at, so the work per mail stays small however long the header is.
KEEP_REFERENCES = 20
MAX_CATCH_UP = 500  # most mails one search finds after a gap in Gmail's history (the newest ones)
_ANGLE_ADDRESS = re.compile(r"<([^<>\s@]+@[^<>\s@]+)>")
_PLAIN_ADDRESS = re.compile(r"[^<>\s@]+@[^<>\s@]+")  # what a usable address looks like, nothing more
_CONTROL = re.compile(r"[\x00-\x08\x0e-\x1b\x7f-\x84\x86-\x9f]")  # control characters that are not whitespace


class HistoryGone(Exception):
    """Gmail keeps change history for about a week (rarely only hours). After that the mail since
    the last good check is found with a search instead."""


class SignInFailed(net.HttpError):
    """Google did not renew the sign-in (access revoked, or Google busy). Every request of the
    account fails the same way until then, so no single mail is to blame."""


class GmailApi:
    def __init__(self, client_id: str, client_secret: str, refresh_token: str):
        self.client_id = client_id
        self.client_secret = client_secret
        self.refresh_token = refresh_token
        self._token = ""
        self._expires = 0.0

    def _headers(self) -> dict:
        if time.time() > self._expires - 60:
            try:
                reply = net.request("POST", TOKEN_URL, form={
                    "client_id": self.client_id,
                    "client_secret": self.client_secret,
                    "refresh_token": self.refresh_token,
                    "grant_type": "refresh_token",
                })
            except net.HttpError as exc:
                # The message carries Google's error field ("invalid_grant": sign in again), never a token.
                raise SignInFailed(exc.status, exc.body, "Gmail sign-in not renewed: " + str(exc)) from None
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
                if exc.status == 404 and not isinstance(exc, SignInFailed):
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

    def inbox_since(self, after_seconds: int) -> list[str]:
        """Ids of the mail in the inbox that arrived after this time (Unix seconds), oldest first."""
        query = urllib.parse.quote(f"in:inbox after:{int(after_seconds)}")
        reply = net.request("GET", f"{API}messages?q={query}&maxResults={MAX_CATCH_UP}", headers=self._headers())
        return [m["id"] for m in reversed(_items(reply, "messages")) if m.get("id")]

    def find_message(self, message_id: str) -> dict | None:
        """The mail in this mailbox with this Message-ID header, as {"id", "threadId"}, or None."""
        query = urllib.parse.quote("rfc822msgid:" + message_id.strip().strip("<>"))
        found = _items(net.request("GET", f"{API}messages?q={query}&maxResults=1", headers=self._headers()), "messages")
        return found[0] if found else None

    def send_as(self) -> list[str]:
        """The addresses this account sends from: its own and its verified "send mail as" aliases."""
        reply = net.request("GET", API + "settings/sendAs", headers=self._headers())
        return [s["sendAsEmail"] for s in _items(reply, "sendAs")
                if s.get("sendAsEmail") and s.get("verificationStatus", "accepted") == "accepted"]

    def get_message(self, message_id: str) -> dict:
        query = "&".join("metadataHeaders=" + h for h in HEADERS)
        return net.request("GET", f"{API}messages/{message_id}?format=metadata&{query}", headers=self._headers())

    def send(self, raw: str, thread_id: str) -> tuple[bool, str, bool]:
        """Returns (ok, error, temporary)."""
        body = {"raw": raw, **({"threadId": thread_id} if thread_id else {})}
        try:
            net.request("POST", API + "messages/send", headers=self._headers(), json_body=body)
            return True, "", False
        except net.HttpError as exc:
            return False, (net.error_text(exc.body) or str(exc))[:300], exc.temporary


def _items(reply, key: str) -> list:
    items = reply.get(key) if isinstance(reply, dict) else None
    return [i for i in items if isinstance(i, dict)] if isinstance(items, list) else []


# ---------------------------------------------------------------------- parsing


def clean_header(value) -> str:
    """One line of plain text: any run of whitespace or line breaks (also \\x85 and \\u2028, which
    the email library counts as line ends) becomes one space, and other control characters go.
    A header built from it can never be split in two, so nothing can be slipped in."""
    return " ".join(_CONTROL.sub("", net.clean(str(value))).split())


def headers_of(message: dict) -> dict:
    """Header values by lowercase name, each made one clean line."""
    return {h["name"].lower(): clean_header(h.get("value", "")) for h in message.get("payload", {}).get("headers", [])}


def is_bulk(headers: dict) -> bool:
    precedence = headers.get("precedence", "").lower()
    return bool(headers.get("list-unsubscribe") or headers.get("list-id")) or precedence in ("bulk", "list", "junk")


def addresses(value: str) -> list[str]:
    """The addresses in a header such as To or Cc (only usable ones: odd ones even make the email
    library fail when a reply is built)."""
    found = [a for _, a in getaddresses([value]) if _PLAIN_ADDRESS.fullmatch(a)]
    # Python 3.13 gives up on some headers it finds malformed; the <address> parts are still plain.
    return found or [m.group(1) for m in _ANGLE_ADDRESS.finditer(value)]


def domain(address: str) -> str:
    return address.rpartition("@")[2].lower()


def sender_of(headers: dict) -> tuple[str, str]:
    """(display name, address); either can be empty."""
    value = headers.get("from", "")
    name, address = parseaddr(value)
    if not _PLAIN_ADDRESS.fullmatch(address):
        # Python 3.13 refuses "Smith, John <john@x.com>" (a comma outside quotes), though the
        # address is plain to see: take the last <address>, and the text before it as the name.
        found = list(_ANGLE_ADDRESS.finditer(value))
        if found:
            name, address = value[:found[-1].start()].strip().strip('"'), found[-1].group(1)
        else:
            name, address = name or address, ""
    return name.strip(), address


def shown_sender(name: str, address: str) -> str:
    """What the phone shows: the name and the real address, so a name made to look like someone
    else ("boss@company.com", sent from hr-portal@evil.example) gives itself away."""
    name = name.strip()
    if not address:
        return (name or "Unknown sender")[:200]
    if not name or name.lower() == address.lower():
        return address[:200]
    room = 200 - len(address) - 3
    return f"{name[:room].rstrip()} ({address})" if room > 0 else address[:200]


def reply_address(headers: dict) -> str:
    """Where a reply goes: the first address in Reply-To, else in From."""
    for field in ("reply-to", "from"):
        found = addresses(headers.get(field, ""))
        if found:
            return found[0][:320]
    return ""


def summary(headers: dict, snippet: str) -> str:
    subject = headers.get("subject", "").strip() or "(no subject)"
    preview = html.unescape(snippet or "").strip()
    return f"{subject}\n{preview}" if preview else subject


def reply_ref(message: dict, headers: dict, account: str = MAIN_ACCOUNT, from_address: str = "") -> dict:
    """What is needed later to answer in the same thread. Stays on the server, never on the phone.
    from_address: one of your aliases to answer from (empty: the account's own address).

    Long mail threads carry a References header that can run to thousands of ids. Only the
    first and the most recent ids are kept (what RFC 5322 suggests when shortening it), so the
    reference always fits in the inbox; Gmail threads the reply by threadId and In-Reply-To."""
    ref = {
        "threadId": str(message.get("threadId", ""))[:100],
        "messageId": headers.get("message-id", "")[:300],
        "references": "",
        "to": reply_address(headers),
        "subject": headers.get("subject", ""),
    }
    if account != MAIN_ACCOUNT:
        ref["account"] = account
    if from_address:
        ref["from"] = from_address[:320]
    ids = headers.get("references", "").split()
    if len(ids) > KEEP_REFERENCES + 1:
        ids = ids[:1] + ids[-KEEP_REFERENCES:]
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


def reply_message_id(reply_key: str, from_address: str) -> str:
    """The same Message-ID on every try of one reply, so a later try can see whether an earlier one
    went out after all (its answer lost on the way) instead of sending it twice."""
    return f"<calm-{hashlib.sha256(reply_key.encode()).hexdigest()[:32]}@{domain(from_address) or 'gmail.com'}>"


def build_reply(ref: dict, text: str, from_address: str, message_id: str = "") -> str:
    """The reply as base64url-encoded email, the form Gmail's send API takes. Every header value is
    made one clean line here too: a reference stored before that was done may still have breaks."""
    msg = EmailMessage()
    msg["To"] = clean_header(ref.get("to", ""))
    if from_address:
        msg["From"] = clean_header(from_address)
    subject = clean_header(ref.get("subject", ""))
    msg["Subject"] = subject if re.match(r"(?i)^re:", subject) else ("Re: " + subject).strip()
    original = clean_header(ref.get("messageId", ""))
    if original:
        msg["In-Reply-To"] = original
        msg["References"] = clean_header(ref.get("references", "") + " " + original)
    if message_id:
        msg["Message-ID"] = message_id
    msg.set_content(net.clean(text))
    try:
        data = msg.as_bytes()
    except UnicodeEncodeError:
        # A mail id or address with non-English letters cannot be written the old ASCII way;
        # written as UTF-8 instead (RFC 6532), which Gmail takes, the reply still goes out.
        data = msg.as_bytes(policy=msg.policy.clone(utf8=True))
    return base64.urlsafe_b64encode(data).decode("ascii")

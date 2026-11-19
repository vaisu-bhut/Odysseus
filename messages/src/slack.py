"""Slack: a Slack app installed with your user token. Slack's Events API calls us for each new
message. We keep what Slack itself would notify you about: direct and group messages, channel
messages that mention you, replies in threads you follow, and @here / @channel (for the digest).
Replies are posted as you, in the same conversation and thread."""

from __future__ import annotations

import hashlib
import hmac
import html
import re
import time
import urllib.parse

import net

API = "https://slack.com/api/"
MAX_AGE_SECONDS = 300
_USER_RE = re.compile(r"<@([A-Z0-9]+)(?:\|[^>]*)?>")
_LINK_RE = re.compile(r"<(https?://[^|>]+)(?:\|([^>]+))?>")
_CHANNEL_RE = re.compile(r"<#([A-Z0-9]+)(?:\|([^>]*))?>")
_SPECIAL_RE = re.compile(r"<!(here|channel|everyone)(?:\|[^>]*)?>")
_OTHER_SPECIAL_RE = re.compile(r"<!([^>|]+)(?:\|([^>]*))?>")  # user groups, dates
_BROADCAST_RE = re.compile(r"<!(?:here|channel|everyone|subteam\^[A-Z0-9]+)(?:\|[^>]*)?>")
# Message kinds without a person behind them (edits, joins, deletions...). file_share is a real message.
_KEEP_SUBTYPES = {None, "file_share", "thread_broadcast"}
# Slack API errors worth trying again.
TEMPORARY_ERRORS = {"ratelimited", "service_unavailable", "fatal_error", "internal_error", "request_timeout"}


def verify(signing_secret: str, headers: dict, body: str, now: float | None = None) -> bool:
    """Slack signs every request; anything unsigned, wrongly signed or older than 5 minutes is refused."""
    headers = {k.lower(): v for k, v in headers.items()}
    timestamp = str(headers.get("x-slack-request-timestamp", ""))
    signature = str(headers.get("x-slack-signature", ""))
    # Slack sends plain ASCII here. Anything else would make the checks below raise, a failed
    # Lambda run for anyone who sends it.
    if not (timestamp.isascii() and timestamp.isdigit()) or not signature.isascii() or not signature.startswith("v0="):
        return False
    if abs((now or time.time()) - int(timestamp)) > MAX_AGE_SECONDS:
        return False
    return hmac.compare_digest(sign(signing_secret, body, int(timestamp)), signature)


def sign(signing_secret: str, body: str, timestamp: int) -> str:
    """Used by tests and the local simulator to make requests the way Slack does."""
    message = f"v0:{timestamp}:{body}".encode("utf-8", "replace")
    return "v0=" + hmac.new(signing_secret.encode(), message, hashlib.sha256).hexdigest()


def keep(event: dict) -> bool:
    return event.get("type") == "message" and event.get("subtype") in _KEEP_SUBTYPES and not event.get("bot_id")


def in_thread(event: dict) -> bool:
    """A reply inside a thread (not the thread's first message)."""
    return bool(event.get("thread_ts")) and event.get("thread_ts") != event.get("ts")


def thread_root(event: dict) -> str:
    """The first message of the thread this message is in, or the message itself."""
    return event.get("thread_ts") or event.get("ts") or ""


def mentions(text: str, user_id: str) -> bool:
    return bool(user_id) and re.search("<@" + re.escape(user_id) + r"(?:\|[^>]*)?>", text or "") is not None


def kind_of(event: dict, me: str, following: bool = False, keywords=()) -> str | None:
    """
    dm         a direct message (also a reply in a DM thread)
    group      a group direct message
    mention    a channel message that mentions you, or has one of your keywords
    thread     a reply in a channel thread you follow
    broadcast  @here, @channel, @everyone or a user group, in a channel
    None       other channel chatter
    """
    channel_type = event.get("channel_type")
    text = event.get("text") or ""
    if channel_type == "im":
        return "dm"
    if channel_type == "mpim":
        return "group"
    if channel_type not in ("channel", "group"):
        return None
    if mentions(text, me) or any(k and re.search(r"(?<!\w)" + re.escape(k) + r"(?!\w)", text, re.IGNORECASE)
                                 for k in keywords):
        return "mention"
    if following:
        return "thread"
    if _BROADCAST_RE.search(text):
        return "broadcast"
    return None


def readable(text: str, name_of, channel_of=None) -> str:
    """Turns Slack's markup into plain text: <@U123> -> @Priya, <https://x|label> -> label (https://x)."""
    text = _USER_RE.sub(lambda m: "@" + name_of(m.group(1)), text or "")
    text = _LINK_RE.sub(lambda m: f"{m.group(2)} ({m.group(1)})" if m.group(2) and m.group(2) != m.group(1) else m.group(1), text)
    text = _CHANNEL_RE.sub(lambda m: "#" + (m.group(2) or (channel_of(m.group(1)) if channel_of else "channel")), text)
    text = _SPECIAL_RE.sub(lambda m: "@" + m.group(1), text)
    # <!subteam^S1|@design> -> @design; <!date^...|Feb 18> -> Feb 18
    text = _OTHER_SPECIAL_RE.sub(lambda m: m.group(2) or ("@" + m.group(1).split("^")[0]), text)
    return html.unescape(text).strip()


def same_text(posted: str, text: str) -> bool:
    """Slack keeps a post with its markup (&amp;, <https://...>): compare the plain words."""
    def plain(value):
        return " ".join(readable(value, lambda user_id: user_id).split())

    return plain(posted) == plain(text)


def _seconds(ts) -> float:
    try:
        return float(ts)
    except (TypeError, ValueError):
        return 0.0


class SlackApi:
    def __init__(self, user_token: str):
        self.headers = {"Authorization": f"Bearer {user_token}"}

    def _call(self, method: str, **params) -> dict:
        reply = net.request("POST", API + method, headers=self.headers, json_body=params, timeout=8)
        if not isinstance(reply, dict):
            raise net.HttpError(0, reply, "Unexpected reply from Slack")
        return reply

    def my_user_id(self) -> str:
        reply = self._call("auth.test")
        if not reply.get("ok"):
            raise net.HttpError(401, reply, "Slack token not accepted: " + str(reply.get("error")))
        return reply["user_id"]

    def user_name(self, user_id: str) -> str:
        """The person's name, or the raw id if Slack cannot say right now (not kept; asked again next time)."""
        try:
            reply = net.request("GET", API + "users.info?user=" + user_id, headers=self.headers, timeout=8)
        except net.HttpError:
            return user_id
        if not isinstance(reply, dict) or not reply.get("ok"):
            return user_id
        user = reply.get("user", {})
        profile = user.get("profile", {})
        # A name of only spaces is no name: the inbox would refuse the message.
        for name in (profile.get("display_name"), profile.get("real_name"), user.get("real_name"), user.get("name")):
            if isinstance(name, str) and name.strip():
                return name.strip()
        return user_id

    def channel_name(self, channel_id: str) -> str:
        try:
            reply = net.request("GET", API + "conversations.info?channel=" + channel_id, headers=self.headers, timeout=8)
        except net.HttpError:
            return channel_id
        if isinstance(reply, dict) and reply.get("ok"):
            return reply.get("channel", {}).get("name") or channel_id
        return channel_id

    def find_post(self, me: str, channel: str, text: str, thread_ts: str | None = None, since: float = 0.0) -> bool:
        """Whether you posted this text there since `since` (Unix seconds). An earlier try whose
        answer was lost may have gone through. Raises HttpError when Slack cannot say right now."""
        query = {"channel": channel, "oldest": f"{since:.6f}", "limit": "100"}
        if thread_ts:
            query["ts"] = thread_ts
        method = "conversations.replies" if thread_ts else "conversations.history"
        reply = net.request("GET", f"{API}{method}?{urllib.parse.urlencode(query)}", headers=self.headers, timeout=8)
        if not isinstance(reply, dict):
            raise net.HttpError(0, reply, "Unexpected reply from Slack")
        if not reply.get("ok"):
            error = str(reply.get("error", "unknown_error"))
            if error in TEMPORARY_ERRORS:
                raise net.HttpError(503, reply, "Slack could not look: " + error)
            return False  # not allowed to look there: posting beats never answering
        return any(m.get("user") == me and _seconds(m.get("ts")) >= since and same_text(m.get("text", ""), text)
                   for m in reply.get("messages") or [] if isinstance(m, dict))

    def post(self, channel: str, text: str, thread_ts: str | None = None) -> tuple[bool, str, bool]:
        """Returns (ok, error, temporary)."""
        params = {"channel": channel, "text": text}
        if thread_ts:
            params["thread_ts"] = thread_ts
        try:
            reply = self._call("chat.postMessage", **params)
        except net.HttpError as exc:
            return False, str(exc), exc.temporary
        if reply.get("ok"):
            return True, "", False
        error = str(reply.get("error", "unknown_error"))
        return False, error, error in TEMPORARY_ERRORS

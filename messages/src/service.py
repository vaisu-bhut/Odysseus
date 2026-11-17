"""Messages service: Slack and Gmail in, filtered, delivered to the inbox; replies sent back.

Two ways in:
  handle_http(event)  Slack's Events API calling the function URL (POST /slack/events)
  tick()              the schedule (every 2 minutes): check Gmail, then send waiting replies
"""

from __future__ import annotations

import base64
import json
import re
import time
import traceback

import gmail as gm
import net
import rules as rl
import slack as sl

NAME_TTL = 7 * 86400
_SAFE_ID = re.compile(r"[^A-Za-z0-9-]")


class Service:
    def __init__(self, inbox, state, rules: dict, slack_api=None, slack_secret: str = "", gmail_api=None,
                 clock=time.time, log=print):
        self.inbox = inbox
        self.state = state
        self.rules = rules
        self.slack = slack_api if slack_api and slack_secret else None
        self.slack_secret = slack_secret
        self.gmail = gmail_api
        self.clock = clock
        self.log = log

    # ------------------------------------------------------------------ http

    def handle_http(self, event: dict) -> dict:
        method = (event.get("requestContext", {}).get("http", {}).get("method") or "GET").upper()
        path = event.get("rawPath") or "/"
        if method == "GET" and path == "/health":
            return _response(200, {"ok": True, "slack": bool(self.slack), "gmail": bool(self.gmail)})
        if method == "POST" and path == "/slack/events" and self.slack:
            return self._slack_event(event)
        return _response(404, {"error": "Not found."})

    def _slack_event(self, event: dict) -> dict:
        body = event.get("body") or ""
        if event.get("isBase64Encoded"):
            body = base64.b64decode(body).decode("utf-8")
        if not sl.verify(self.slack_secret, event.get("headers") or {}, body, self.clock()):
            return _response(401, {"error": "Bad signature."})
        try:
            payload = json.loads(body)
        except json.JSONDecodeError:
            return _response(400, {"error": "Body must be JSON."})
        if payload.get("type") == "url_verification":
            return _response(200, {"challenge": payload.get("challenge", "")})
        if payload.get("type") != "event_callback":
            return _response(200, {"ignored": "not an event"})

        ev = payload.get("event") or {}
        me = self._slack_me()
        if not sl.keep(ev) or ev.get("user") == me:
            return _response(200, {"ignored": "not a message from someone else"})
        kind = sl.kind_of(ev, me)
        if not kind:
            return _response(200, {"ignored": "channel message without a mention"})

        name = self._slack_name(ev.get("user", ""))
        text = sl.readable(ev.get("text", ""), self._slack_name) or "(sent a file)"
        decision = rl.classify(self.rules, "slack", name, text, kind)
        if decision == rl.DROP:
            return _response(200, {"ignored": "filtered out"})
        chat = {"dm": "Direct message", "group": "Group message"}.get(kind) or "#" + self._slack_channel(ev.get("channel", ""))
        # Replies go into the same thread; a reply to a channel mention starts a thread under it.
        thread_ts = ev.get("thread_ts") or (ev.get("ts") if kind == "mention" else None)
        message = {
            "id": ("slack-" + _SAFE_ID.sub("", payload.get("event_id", "") or ev.get("ts", "")))[:64],
            "platform": "slack",
            "chat": chat[:200],
            "sender": name[:200],
            "text": text[:2000],
            "sentAt": int(float(ev.get("ts", self.clock())) * 1000),
            "priority": decision,
            "ref": {"channel": ev.get("channel", ""), **({"thread_ts": thread_ts} if thread_ts else {})},
        }
        try:
            self.inbox.deliver(message)
        except net.HttpError as exc:
            # A non-200 answer makes Slack retry the event; the inbox ignores repeats.
            self.log(json.dumps({"level": "error", "where": "slack deliver", "error": str(exc)}))
            return _response(503, {"error": "Inbox unavailable, Slack will retry."})
        return _response(200, {"delivered": message["id"], "priority": decision})

    def _slack_me(self) -> str:
        me = self.state.get("slack:me")
        if not me:
            me = self.slack.my_user_id()
            self.state.put("slack:me", me, NAME_TTL)
        return me

    def _slack_name(self, user_id: str) -> str:
        if not user_id:
            return "Someone"
        cached = self.state.get("slack:user:" + user_id)
        if cached:
            return cached
        name = self.slack.user_name(user_id)
        # A failed lookup returns the raw id; do not keep that for a week, try again next time.
        if name and name != user_id:
            self.state.put("slack:user:" + user_id, name, NAME_TTL)
        return name

    def _slack_channel(self, channel_id: str) -> str:
        cached = self.state.get("slack:channel:" + channel_id)
        if cached:
            return cached
        name = self.slack.channel_name(channel_id)
        if name and name != channel_id:
            self.state.put("slack:channel:" + channel_id, name, NAME_TTL)
        return name

    # ------------------------------------------------------------------ schedule

    def tick(self) -> dict:
        out = {}
        if self.gmail:
            out["gmail"] = self._guard("gmail", self._check_gmail)
        out["replies"] = self._guard("replies", self._send_replies)
        return out

    def _guard(self, where: str, step):
        """One failing step is logged and does not stop the others. The next tick tries again."""
        try:
            return step()
        except Exception as exc:  # noqa: BLE001
            self.log(json.dumps({"level": "error", "where": where, "error": f"{type(exc).__name__}: {exc}",
                                 "trace": traceback.format_exc(limit=3)}))
            return {"error": type(exc).__name__}

    def _check_gmail(self) -> dict:
        start = self.state.get("gmail:historyId")
        if not start:
            # First run: start from now; older mail is not sent to the phone.
            self._remember_gmail_start()
            return {"started": True}
        try:
            ids, latest = self.gmail.new_message_ids(start)
        except gm.HistoryGone:
            self._remember_gmail_start()
            return {"restarted": True}

        me = (self.state.get("gmail:address") or "").lower()
        delivered = dropped = 0
        for message_id in ids:
            message = self.gmail.get_message(message_id)
            headers = gm.headers_of(message)
            name, address = gm.sender_of(headers)
            if me and address.lower() == me:
                continue
            text = gm.summary(headers, message.get("snippet", ""))
            decision = rl.classify(self.rules, "gmail", f"{name} <{address}>", text, "mail",
                                   message.get("labelIds", []), gm.is_bulk(headers))
            if decision == rl.DROP:
                dropped += 1
                continue
            self.inbox.deliver({
                "id": ("gmail-" + _SAFE_ID.sub("", message_id))[:64],
                "platform": "gmail",
                "chat": "Email",
                "sender": name[:200],
                "text": text[:2000],
                "sentAt": int(message.get("internalDate") or self.clock() * 1000),
                "priority": decision,
                "ref": gm.reply_ref(message, headers),
            })
            delivered += 1
        # Only now: if a delivery failed above, the next tick reads the same mail again
        # (the inbox ignores the ones it already has).
        self.state.put("gmail:historyId", latest)
        return {"delivered": delivered, "dropped": dropped}

    def _remember_gmail_start(self) -> None:
        profile = self.gmail.profile()
        self.state.put("gmail:historyId", str(profile["historyId"]))
        self.state.put("gmail:address", profile.get("emailAddress", ""))

    def _send_replies(self) -> dict:
        counts = {"sent": 0, "failed": 0, "retry": 0}
        for reply in self.inbox.pending_replies():
            platform, ref, text = reply.get("platform"), reply.get("ref") or {}, reply.get("text", "")
            if platform == "slack" and self.slack:
                ok, error, temporary = self.slack.post(ref.get("channel", ""), text, ref.get("thread_ts"))
            elif platform == "gmail" and self.gmail:
                raw = gm.build_reply(ref, text, self.state.get("gmail:address") or "")
                ok, error, temporary = self.gmail.send(raw, ref.get("threadId", ""))
            else:
                ok, error, temporary = False, f"Replies to {platform} are not set up.", False
            self.inbox.report(reply["key"], ok, error, temporary)
            counts["sent" if ok else ("retry" if temporary else "failed")] += 1
        return counts


def _response(status: int, body) -> dict:
    return {"statusCode": status, "headers": {"content-type": "application/json"}, "body": json.dumps(body)}

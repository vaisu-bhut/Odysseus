"""Messages service: Slack and Gmail in, filtered, delivered to the inbox; replies sent back.

Two ways in:
  handle_http(event)  Slack's Events API calling the function URL (POST /slack/events)
  tick()              the schedule (every 2 minutes): deliver anything that was waiting, check each
                      Gmail account, then send the replies written on the phone

Nothing is lost while the inbox is down: a message it cannot take right now waits in the state
table and goes out on a later tick. A message the inbox refuses outright is logged and skipped,
so it can never hold up the ones behind it.
"""

from __future__ import annotations

import base64
import hashlib
import json
import re
import time
import traceback

import gmail as gm
import net
import rules as rl
import slack as sl

NAME_TTL = 7 * 86400
FOLLOW_TTL = 90 * 86400   # a Slack thread stays followed this long after you last wrote in it
QUEUE = "queue"           # set of waiting messages as "<sentAt>|<id>"; each is kept under "queue:<id>"
QUEUE_TTL = 7 * 86400     # how long a message waits for the inbox
QUEUE_BATCH = 200         # most waiting messages sent in one tick
SEEN_TTL = 14 * 86400     # the same mail arriving in two of your accounts shows once
SENT_TTL = 7 * 86400      # a reply already sent is never sent twice, even if reporting it failed
CLAIM_TTL = 90            # seconds one tick holds a reply it is sending, so an overlapping tick skips it
TICK_SECONDS = 45         # a tick's own time limit when the caller gives none (the Lambda allows 60)
TICK_MARGIN = 8           # seconds kept free at the end of a tick to save progress
REFUSED_STATUSES = (400, 413)  # the inbox found the message itself wrong: sending it again cannot help
_SAFE_ID = re.compile(r"[^A-Za-z0-9-]")

DELIVERED, QUEUED, REFUSED, FAILED = "delivered", "queued", "refused", "failed"


class Service:
    def __init__(self, inbox, state, rules: dict, slack_api=None, slack_secret: str = "", gmail_api=None,
                 gmail_accounts: dict | None = None, clock=time.time, log=print):
        """gmail_api is the main Gmail account; gmail_accounts adds more, as {label: api}."""
        self.inbox = inbox
        self.state = state
        self.rules = rules
        self.slack = slack_api if slack_api and slack_secret else None
        self.slack_secret = slack_secret
        self.clock = clock
        self.log = log
        self._me = ""  # your Slack user id, kept while this copy of the function stays warm
        self._deadline = float("inf")
        self.gmail: dict = {}  # label -> Gmail API, main first
        if gmail_api is not None:
            self.gmail[gm.MAIN_ACCOUNT] = gmail_api
        for label, api in (gmail_accounts or {}).items():
            if api is None:
                continue
            if not gm.ACCOUNT_RE.match(label):
                self._log("error", "gmail", f"Account label {label!r} must be 1-16 lowercase letters or digits; skipped.")
                continue
            self.gmail.setdefault(label, api)

    # ------------------------------------------------------------------ http

    def handle_http(self, event: dict) -> dict:
        method = (event.get("requestContext", {}).get("http", {}).get("method") or "GET").upper()
        path = event.get("rawPath") or "/"
        if method == "GET" and path == "/health":
            return _response(200, {"ok": True, "slack": bool(self.slack), "gmailAccounts": len(self.gmail)})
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
        if ev.get("type") == "message" and me and ev.get("user") == me:
            # Something you wrote, on another device or from the phone. Slack now notifies you
            # about replies in that thread, so it is followed here too.
            if ev.get("channel_type") in ("channel", "group"):
                self._follow(ev.get("channel", ""), sl.thread_root(ev))
            return _response(200, {"ignored": "your own message"})
        if not sl.keep(ev):
            return _response(200, {"ignored": "not a message from someone else"})

        channel = ev.get("channel", "")
        in_channel = ev.get("channel_type") in ("channel", "group")
        following = in_channel and sl.in_thread(ev) and self._following(channel, ev.get("thread_ts", ""))
        kind = sl.kind_of(ev, me, following, self.rules.get("slack", {}).get("keywords", []))
        if not kind:
            return _response(200, {"ignored": "channel message that is not for you"})
        if in_channel and sl.mentions(ev.get("text", ""), me):
            # Slack follows a thread for you once you are mentioned in it (a keyword is not enough).
            self._follow(channel, sl.thread_root(ev))

        name = self._slack_name(ev.get("user", ""))
        text = sl.readable(ev.get("text", ""), self._slack_name, self._slack_channel) or "(sent a file)"
        decision = rl.classify(self.rules, "slack", name, text, kind)
        if decision == rl.DROP:
            return _response(200, {"ignored": "filtered out"})
        chat = {"dm": "Direct message", "group": "Group message"}.get(kind) or "#" + self._slack_channel(channel)
        if sl.in_thread(ev):
            chat += ", thread"
        # A reply goes to the same thread. In a channel, answering a top-level message starts a
        # thread under it, so the channel itself stays quiet.
        thread_ts = ev.get("thread_ts") or (ev.get("ts") if in_channel else None)
        message = {
            "id": ("slack-" + _SAFE_ID.sub("", payload.get("event_id", "") or ev.get("ts", "")))[:64],
            "platform": "slack",
            "chat": chat[:200],
            "sender": name[:200],
            "text": text[:2000],
            "sentAt": int(float(ev.get("ts") or self.clock()) * 1000),
            "priority": decision,
            "ref": {"channel": channel, **({"thread_ts": thread_ts} if thread_ts else {})},
        }
        result = self._deliver(message)
        if result == FAILED:
            # Could not deliver it or keep it for later: a non-200 answer makes Slack send it again.
            return _response(503, {"error": "Inbox unavailable, Slack will retry."})
        return _response(200, {result: message["id"], "priority": decision})

    def _slack_me(self) -> str:
        if self._me:
            return self._me
        me = self.state.get("slack:me")
        if not me:
            me = self.slack.my_user_id()
            self.state.put("slack:me", me, NAME_TTL)
        self._me = me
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

    def _follow(self, channel: str, root: str) -> None:
        if channel and root:
            self.state.put(f"slack:thread:{channel}:{root}", True, FOLLOW_TTL)

    def _following(self, channel: str, root: str) -> bool:
        return bool(channel and root and self.state.get(f"slack:thread:{channel}:{root}"))

    # ------------------------------------------------------------------ delivery

    def _deliver(self, message: dict) -> str:
        """DELIVERED; QUEUED (the inbox did not take it now, a later tick sends it); REFUSED (the
        inbox found the message itself wrong, logged); FAILED (could not even keep it for later).

        Only a "bad message" answer (400, 413) counts as refused. Anything else (no answer, a
        wrong token, a wrong address, the inbox busy) is kept: once that is fixed, it goes out."""
        try:
            self.inbox.deliver(message)
            return DELIVERED
        except net.HttpError as exc:
            if exc.status in REFUSED_STATUSES:
                self._log("error", "deliver", f"Inbox refused {message['id']}: {exc} {exc.body}")
                return REFUSED
            self._log("warning", "deliver", f"Inbox did not take {message['id']}, keeping it for later: {exc}")
        try:
            self.state.put(QUEUE + ":" + message["id"], message, QUEUE_TTL)
            self.state.add(QUEUE, f"{int(message.get('sentAt') or 0):013d}|{message['id']}")
            return QUEUED
        except Exception as exc:  # noqa: BLE001
            self._log("error", "queue", f"Could not keep {message['id']} for later: {type(exc).__name__}: {exc}")
            return FAILED

    def _send_queue(self) -> dict:
        # Members sort oldest first by themselves, so only what is sent this tick is read.
        members = self.state.members(QUEUE)
        if not members:
            return {}
        sent = refused = gone = 0
        for member in members[:QUEUE_BATCH]:
            if self._out_of_time():
                break
            message_id = member.split("|", 1)[-1]
            message = self.state.get(QUEUE + ":" + message_id, consistent=True)
            if message is None:  # already sent, or waited longer than QUEUE_TTL
                self.state.remove(QUEUE, member)
                gone += 1
                continue
            try:
                self.inbox.deliver(message)
                sent += 1
            except net.HttpError as exc:
                if exc.status not in REFUSED_STATUSES:
                    break  # still not taking messages; the rest waits for the next tick
                self._log("error", "queue", f"Inbox refused {message_id}: {exc} {exc.body}")
                refused += 1
            self.state.delete(QUEUE + ":" + message_id)
            self.state.remove(QUEUE, member)
        return {"sent": sent, "refused": refused, "waiting": len(members) - sent - refused - gone}

    # ------------------------------------------------------------------ schedule

    def tick(self, time_left_ms: int | None = None) -> dict:
        """time_left_ms: how long the caller lets this run (the Lambda's remaining time). Each
        step stops in time and saves how far it got; the next tick goes on from there."""
        budget = time_left_ms / 1000 - TICK_MARGIN if time_left_ms else TICK_SECONDS
        self._deadline = self.clock() + max(budget, 5)
        try:
            # Replies first: they are few and the person who wrote them is waiting.
            out = {"replies": self._guard("replies", self._send_replies)}
            out["queue"] = self._guard("queue", self._send_queue)
            if self.gmail:
                mine = self._my_addresses()
                out["gmail"] = {label: self._guard("gmail " + label, lambda l=label, a=api: self._check_gmail(l, a, mine))
                                for label, api in self.gmail.items()}
            return out
        finally:
            self._deadline = float("inf")

    def _out_of_time(self) -> bool:
        return self.clock() >= self._deadline

    def _guard(self, where: str, step):
        """One failing step is logged and does not stop the others. The next tick tries again."""
        try:
            return step()
        except Exception as exc:  # noqa: BLE001
            self.log(json.dumps({"level": "error", "where": where, "error": f"{type(exc).__name__}: {exc}",
                                 "trace": traceback.format_exc(limit=3)}))
            return {"error": type(exc).__name__}

    @staticmethod
    def _gkey(label: str, name: str) -> str:
        # The main account keeps the keys from before several accounts were possible.
        return f"gmail:{name}" if label == gm.MAIN_ACCOUNT else f"gmail:{label}:{name}"

    def _my_addresses(self) -> set[str]:
        addresses = (self.state.get(self._gkey(label, "address")) for label in self.gmail)
        return {a.lower() for a in addresses if a}

    def _check_gmail(self, label: str, api, mine: set[str]) -> dict:
        start = self.state.get(self._gkey(label, "historyId"))
        if not start:
            # First run: start from now; older mail is not sent to the phone.
            self._remember_gmail_start(label, api)
            return {"started": True}
        try:
            found, latest = api.new_message_ids(start)
        except gm.HistoryGone:
            self._remember_gmail_start(label, api)
            return {"restarted": True}

        several = len(self.gmail) > 1
        chat = (self.state.get(self._gkey(label, "address")) or label) if several else "Email"
        prefix = "gmail-" if label == gm.MAIN_ACCOUNT else f"gmail-{label}-"
        counts = {"delivered": 0, "dropped": 0}
        for message_id, history_id in found:
            if self._out_of_time():
                # A long backlog: save how far this tick got (just before this mail's change) and
                # go on from there next time, instead of starting over and never finishing.
                if history_id.isdigit():
                    self.state.put(self._gkey(label, "historyId"), str(int(history_id) - 1))
                counts["more"] = True
                return counts
            try:
                message = api.get_message(message_id)
            except net.HttpError as exc:
                if exc.status == 404:  # deleted before it was read; nothing to show
                    continue
                raise
            headers = gm.headers_of(message)
            name, address = gm.sender_of(headers)
            if address.lower() in mine:
                continue  # your own mail, from any of your accounts
            seen = self._seen_key(headers) if several else ""
            if seen and self.state.get(seen):
                continue  # the same mail already came in through another of your accounts
            text = gm.summary(headers, message.get("snippet", ""))
            decision = rl.classify(self.rules, "gmail", f"{name} <{address}>", text, "mail",
                                   message.get("labelIds", []), gm.is_bulk(headers))
            if decision == rl.DROP:
                counts["dropped"] += 1
                continue
            result = self._deliver({
                "id": (prefix + _SAFE_ID.sub("", message_id))[:64],
                "platform": "gmail",
                "chat": chat[:200],
                "sender": name[:200],
                "text": text[:2000],
                "sentAt": int(message.get("internalDate") or self.clock() * 1000),
                "priority": decision,
                "ref": gm.reply_ref(message, headers, label),
            })
            if result == FAILED:
                # Stop here without moving on: the next tick reads the same mail again (the inbox
                # ignores the ones it already has).
                raise RuntimeError("A message could not be delivered or kept for later.")
            counts[result] = counts.get(result, 0) + 1
            if seen and result != REFUSED:
                self.state.put(seen, True, SEEN_TTL)
        self.state.put(self._gkey(label, "historyId"), latest)
        return counts

    @staticmethod
    def _seen_key(headers: dict) -> str:
        message_id = headers.get("message-id", "").strip()
        return "gmail:seen:" + hashlib.sha256(message_id.encode()).hexdigest()[:32] if message_id else ""

    def _remember_gmail_start(self, label: str, api) -> None:
        profile = api.profile()
        self.state.put(self._gkey(label, "historyId"), str(profile["historyId"]))
        self.state.put(self._gkey(label, "address"), profile.get("emailAddress", ""))

    def _send_replies(self) -> dict:
        counts = {"sent": 0, "failed": 0, "retry": 0}
        for reply in self.inbox.pending_replies():
            if self._out_of_time():
                break
            done = "sent:" + reply["key"]
            if self.state.get(done, consistent=True):
                # Sent last time, but telling the inbox failed. Report it again; never send twice.
                self.inbox.report(reply["key"], True)
                counts["sent"] += 1
                continue
            # Two ticks can overlap (a slow one and the next). Only the one holding the claim sends.
            claim = "sending:" + reply["key"]
            if not self.state.claim(claim, CLAIM_TTL):
                continue
            try:
                ok, error, temporary = self._send_one(reply)
            except Exception as exc:  # noqa: BLE001  (one broken reply must not block the rest)
                self._log("error", "reply", f"Reply {reply['key']} could not be sent: {type(exc).__name__}: {exc}")
                ok, error, temporary = False, "Could not be sent.", False
            if ok:
                try:
                    self.state.put(done, True, SENT_TTL)
                except Exception as exc:  # noqa: BLE001
                    self._log("warning", "reply", f"Could not note reply {reply['key']} as sent: {exc}")
            try:
                self.state.delete(claim)
            except Exception:  # noqa: BLE001  (it runs out by itself)
                pass
            self.inbox.report(reply["key"], ok, error, temporary)
            counts["sent" if ok else ("retry" if temporary else "failed")] += 1
        return counts

    def _send_one(self, reply: dict) -> tuple[bool, str, bool]:
        platform, ref, text = reply.get("platform"), reply.get("ref") or {}, reply.get("text", "")
        if platform == "slack" and self.slack:
            ok, error, temporary = self.slack.post(ref.get("channel", ""), text, ref.get("thread_ts"))
            if ok and ref.get("thread_ts"):
                try:
                    self._follow(ref.get("channel", ""), ref["thread_ts"])  # you wrote in it: follow it
                except Exception as exc:  # noqa: BLE001
                    self._log("warning", "reply", f"Could not follow the thread: {exc}")
            return ok, error, temporary
        if platform == "gmail" and self.gmail:
            label = ref.get("account") or gm.MAIN_ACCOUNT
            api = self.gmail.get(label)
            if api is None:
                return False, f"The Gmail account '{label}' is no longer connected.", False
            if not ref.get("to"):
                return False, "No address to reply to.", False
            raw = gm.build_reply(ref, text, self.state.get(self._gkey(label, "address")) or "")
            return api.send(raw, ref.get("threadId", ""))
        return False, f"Replies to {platform} are not set up.", False

    def _log(self, level: str, where: str, error: str) -> None:
        self.log(json.dumps({"level": level, "where": where, "error": error}))


def _response(status: int, body) -> dict:
    return {"statusCode": status, "headers": {"content-type": "application/json"}, "body": json.dumps(body)}

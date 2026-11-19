"""Messages service: Slack and Gmail in, filtered, delivered to the inbox; replies sent back.

Two ways in:
  handle_http(event)  Slack's Events API calling the function URL (POST /slack/events)
  tick()              the schedule (every 2 minutes): send the replies written on the phone,
                      deliver anything that was waiting, then check each Gmail account

Nothing is lost while the inbox is down: a message it cannot take right now waits in the state
table and goes out on a later tick. A message the inbox refuses outright is logged and skipped,
so it can never hold up the ones behind it. So is a mail that cannot be read, or that keeps
cutting the tick off.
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
QUEUE = "queue"           # waiting messages: each is kept under "queue:<id>", in the order "<sentAt>|<id>"
QUEUE_TTL = 7 * 86400     # how long a message waits for the inbox
QUEUE_BATCH = 200         # most waiting messages sent in one tick
SEEN_TTL = 14 * 86400     # the same mail arriving in two of your accounts shows once
SENT_TTL = 7 * 86400      # a reply already sent is never sent twice, even if reporting it failed
CLAIM_TTL = 90            # seconds one tick holds a reply it is sending, so an overlapping tick skips it
TICK_SECONDS = 45         # a tick's own time limit when the caller gives none (the Lambda allows 60)
TICK_MARGIN = 8           # seconds kept free at the end of a tick to save progress
MAIL_TRIES = 3            # a mail whose handling keeps being cut off (the run stopped mid-way) is skipped after this
MARK_TTL = 7 * 86400      # how long the note "trying <mail>, try n" is kept
CATCH_UP_TTL = 7 * 86400  # mail found after a gap in Gmail's history waits this long to be worked through
CATCH_UP_MARGIN = 600     # seconds of overlap when searching since the last good check (the inbox drops repeats)
ALIASES_TTL = 86400       # Gmail's "send mail as" addresses are asked for again after a day
POSTED_SKEW = 60          # seconds of clock difference allowed when looking for an earlier try's Slack post
REFUSED_STATUSES = (400, 413)  # the inbox found the message itself wrong: sending it again cannot help
_SAFE_ID = re.compile(r"[^A-Za-z0-9-]")

DELIVERED, QUEUED, REFUSED, FAILED = "delivered", "queued", "refused", "failed"


class NotKept(Exception):
    """The inbox did not take a message and the state table could not keep it for later."""


class Service:
    def __init__(self, inbox, state, rules: dict, slack_api=None, slack_secret: str = "", gmail_api=None,
                 gmail_accounts: dict | None = None, clock=time.time, log=print):
        """gmail_api is the main Gmail account; gmail_accounts adds more, as {label: api}."""
        self.inbox = inbox
        self.state = state
        self.rules = rules
        self.slack = slack_api if slack_api and slack_secret else None
        # The signing secret alone is enough to answer Slack's URL check (set up before the token).
        self.slack_secret = slack_secret
        self.clock = clock
        self.log = log
        self._me = ""  # your Slack user id, kept while this copy of the function stays warm
        self._deadline = float("inf")
        self._old_queue_moved = False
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
        if method == "POST" and path == "/slack/events" and self.slack_secret:
            return self._slack_event(event)
        return _response(404, {"error": "Not found."})

    def _slack_event(self, event: dict) -> dict:
        body = event.get("body") or ""
        if event.get("isBase64Encoded"):
            try:
                body = base64.b64decode(body).decode("utf-8", "replace")
            except ValueError:
                return _response(400, {"error": "Body is not base64."})
        if not sl.verify(self.slack_secret, event.get("headers") or {}, body, self.clock()):
            return _response(401, {"error": "Bad signature."})
        try:
            payload = json.loads(body)
        except json.JSONDecodeError:
            return _response(400, {"error": "Body must be JSON."})
        if not isinstance(payload, dict):
            return _response(400, {"error": "Body must be a JSON object."})
        if payload.get("type") == "url_verification":
            return _response(200, {"challenge": payload.get("challenge", "")})
        if not self.slack:
            return _response(200, {"ignored": "Slack is not fully set up yet (no user token)"})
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
        # A reply in a thread you started is followed even before your own first message's event
        # gets here (Slack sends events side by side): the reply names the thread's author.
        following = in_channel and sl.in_thread(ev) and (
            ev.get("parent_user_id") == me or self._following(channel, ev.get("thread_ts", "")))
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
        # A name of only spaces is no name: the inbox would refuse the message.
        name = (self.slack.user_name(user_id) or "").strip()
        # A failed lookup returns the raw id; do not keep that for a week, try again next time.
        if name and name != user_id:
            self.state.put("slack:user:" + user_id, name, NAME_TTL)
        return name or user_id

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
        # Consistent: the follow may have been written a moment ago, by the event just before.
        return bool(channel and root and self.state.get(f"slack:thread:{channel}:{root}", consistent=True))

    # ------------------------------------------------------------------ delivery

    def _deliver(self, message: dict) -> str:
        """DELIVERED; QUEUED (the inbox did not take it now, a later tick sends it); REFUSED (the
        inbox found the message itself wrong, logged); FAILED (could not even keep it for later).

        Only a "bad message" answer (400, 413) counts as refused. Anything else (no answer, a
        wrong token, a wrong address, the inbox busy) is kept: once that is fixed, it goes out."""
        message = _clean(message)
        try:
            self.inbox.deliver(message)
            return DELIVERED
        except net.HttpError as exc:
            if exc.status in REFUSED_STATUSES:
                self._log("error", "deliver", f"Inbox refused {message['id']}: {exc}")
                return REFUSED
            self._log("warning", "deliver", f"Inbox did not take {message['id']}, keeping it for later: {exc}")
        try:
            order = f"{int(message.get('sentAt') or 0):013d}|{message['id']}"
            self.state.enqueue(QUEUE, order, QUEUE + ":" + message["id"], message, QUEUE_TTL)
            return QUEUED
        except Exception as exc:  # noqa: BLE001
            self._log("error", "queue", f"Could not keep {message['id']} for later: {type(exc).__name__}: {exc}")
            return FAILED

    def _send_queue(self) -> dict:
        self._move_old_queue()
        # Listed oldest first, and only what is sent this tick is read.
        keys = self.state.waiting(QUEUE, QUEUE_BATCH)
        if not keys:
            return {}
        sent = refused = gone = 0
        for key in keys:
            if self._out_of_time():
                break
            message = self.state.get(key, consistent=True)
            if message is None:  # already sent, or waited longer than QUEUE_TTL
                self.state.delete(key)
                gone += 1
                continue
            try:
                self.inbox.deliver(message)
                sent += 1
            except net.HttpError as exc:
                if exc.status not in REFUSED_STATUSES:
                    break  # still not taking messages; the rest waits for the next tick
                self._log("error", "queue", f"Inbox refused {key}: {exc}")
                refused += 1
            self.state.delete(key)
        return {"sent": sent, "refused": refused, "waiting": len(keys) - sent - refused - gone}

    def _move_old_queue(self) -> None:
        """Waiting messages used to be listed in one set item ("queue"), billed in full on every
        change and full at about 10,000. Each now has its own item; this moves any left in the
        old list, once per warm copy of the function."""
        if self._old_queue_moved:
            return
        for member in self.state.members(QUEUE):
            key = QUEUE + ":" + member.split("|", 1)[-1]
            message = self.state.get(key, consistent=True)
            if message is not None:
                self.state.enqueue(QUEUE, member, key, message, QUEUE_TTL)
            self.state.remove(QUEUE, member)
        self._old_queue_moved = True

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
                own = self._own_addresses()
                out["gmail"] = {label: self._guard("gmail " + label, lambda l=label, a=api: self._check_gmail(l, a, own))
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

    def _own_addresses(self) -> dict:
        return {label: self._addresses_of(label, api) for label, api in self.gmail.items()}

    def _addresses_of(self, label: str, api) -> list[str]:
        """The account's address, then its "send mail as" aliases, lowercase. The aliases are asked
        from Gmail once a day; while that fails, the address alone is used."""
        address = self.state.get(self._gkey(label, "address"))
        if not address:
            return []
        aliases = self.state.get(self._gkey(label, "aliases"))
        if aliases is None:
            try:
                aliases = [a.lower() for a in api.send_as()]
                self.state.put(self._gkey(label, "aliases"), aliases, ALIASES_TTL)
            except Exception as exc:  # noqa: BLE001
                self._log("warning", "gmail " + label, f"Could not read the send-as addresses: {type(exc).__name__}: {exc}")
                aliases = []
                try:
                    self.state.put(self._gkey(label, "aliases"), aliases, 3600)  # ask again in an hour
                except Exception:  # noqa: BLE001
                    pass
        return list(dict.fromkeys(a.lower() for a in [address, *aliases] if a))

    def _check_gmail(self, label: str, api, own: dict) -> dict:
        start = self.state.get(self._gkey(label, "historyId"))
        if not start:
            # First run: start from now; older mail is not sent to the phone.
            self._save_gmail_start(label, api.profile())
            return {"started": True}
        counts = {"delivered": 0, "dropped": 0}
        checked = self.clock()
        try:
            found, latest = api.new_message_ids(start)
        except gm.HistoryGone:
            self._restart_gmail(label, api, counts)
            found, latest = [], None
        # Mail found in a gap of Gmail's history goes first: it is the oldest.
        pending = self.state.get(self._gkey(label, "catchUp"))
        if pending:
            done = self._handle_mails(label, api, own, [(m, "") for m in pending], counts)
            if done < len(pending):
                self.state.put(self._gkey(label, "catchUp"), pending[done:], CATCH_UP_TTL)
                counts["more"] = True
                return counts
            self.state.delete(self._gkey(label, "catchUp"))
        done = self._handle_mails(label, api, own, found, counts)
        if done < len(found):
            # A long backlog: save how far this tick got and go on from there next time, instead
            # of starting over and never finishing.
            self.state.put(self._gkey(label, "historyId"), _resume_point(start, found, done))
            counts["more"] = True
        elif latest is not None and latest != start:
            self.state.put(self._gkey(label, "historyId"), latest)
            # All mail up to this check is handled: a search after a gap in the history starts here.
            self.state.put(self._gkey(label, "checkedAt"), checked)
        return counts

    def _restart_gmail(self, label: str, api, counts: dict) -> None:
        """Gmail's change history since the last check is gone (it keeps about a week, rarely only
        hours). Go on from now, and look for the mail in the gap with a search since the last good
        check; it is worked through like any other mail (the inbox ignores what it already has)."""
        since = self.state.get(self._gkey(label, "checkedAt"))
        profile = api.profile()  # before the search: mail arriving meanwhile is in the history after it
        found = api.inbox_since(int(since) - CATCH_UP_MARGIN) if since else []
        if found:
            earlier = self.state.get(self._gkey(label, "catchUp")) or []
            self.state.put(self._gkey(label, "catchUp"), list(dict.fromkeys(earlier + found)), CATCH_UP_TTL)
        self._save_gmail_start(label, profile)
        self.state.delete(self._gkey(label, "trying"))  # a place in the old list means nothing in the new one
        counts["restarted"] = True
        if since:
            more = ", only the newest are kept" if len(found) >= gm.MAX_CATCH_UP else ""
            when = time.strftime("%Y-%m-%d %H:%M UTC", time.gmtime(int(since)))
            self._log("warning", "gmail " + label, f"Gmail's history ran out; going on from now, and going "
                      f"through the mail since {when} ({len(found)} found{more}).")
        else:
            self._log("warning", "gmail " + label,
                      "Gmail's history ran out; going on from now. Mail since the last check may be missing.")

    def _save_gmail_start(self, label: str, profile: dict) -> None:
        self.state.put(self._gkey(label, "historyId"), str(profile["historyId"]))
        self.state.put(self._gkey(label, "address"), profile.get("emailAddress", ""))
        self.state.put(self._gkey(label, "checkedAt"), self.clock())

    def _handle_mails(self, label: str, api, own: dict, mails: list, counts: dict) -> int:
        """Works through mails [(message id, history record id)] in order. Returns how many are
        done: all of them, unless the tick ran out of time.

        Each mail is noted first ("trying <id>, try n"). A run cut off while handling one (too
        slow, too big, the Lambda stopped) leaves the note behind: the next run goes on from that
        mail, and skips it after MAIL_TRIES such tries, so no mail can block the account for good."""
        if not mails:
            return 0
        mark = self._gkey(label, "trying")
        trying = self.state.get(mark, consistent=True) or {}
        ids = [message_id for message_id, _ in mails]
        # A run cut off while handling this mail had finished the ones before it.
        first = ids.index(trying["id"]) if trying.get("id") in ids else 0
        noted = False
        for i in range(first, len(mails)):
            message_id = mails[i][0]
            if self._out_of_time():
                if noted:
                    self.state.delete(mark)
                return i
            tries = trying.get("try", 0) + 1 if trying.get("id") == message_id else 1
            if tries > MAIL_TRIES:
                self._log("error", "gmail " + label, f"Skipped mail {message_id}: {MAIL_TRIES} tries were cut off.")
                counts["skipped"] = counts.get("skipped", 0) + 1
                continue
            trying = {"id": message_id, "try": tries}
            self.state.put(mark, trying, MARK_TTL)
            noted = True
            try:
                result = self._handle_mail(label, api, message_id, own)
            except Exception:
                # It ended with an error (Gmail or the inbox down), it was not cut off: no try used.
                self._forget_try(mark, trying)
                raise
            if result:
                counts[result] = counts.get(result, 0) + 1
        if trying:
            self.state.delete(mark)
        return len(mails)

    def _forget_try(self, mark: str, trying: dict) -> None:
        try:
            if trying["try"] > 1:
                self.state.put(mark, {**trying, "try": trying["try"] - 1}, MARK_TTL)
            else:
                self.state.delete(mark)
        except Exception:  # noqa: BLE001  (the error being raised is the one worth reporting)
            pass

    def _handle_mail(self, label: str, api, message_id: str, own: dict) -> str | None:
        """Reads one mail and passes it on; returns what happened (a key of the counts), or None
        when there is nothing to show. A mail that cannot be read or understood is logged and
        skipped. An error that is not the mail's fault is raised, so it is tried again later."""
        try:
            message = api.get_message(message_id)
            headers = gm.headers_of(message)
            out = self._mail_for_phone(label, message_id, message, headers, own)
        except Exception as exc:  # noqa: BLE001
            if isinstance(exc, net.HttpError) and exc.status == 404 and not isinstance(exc, gm.SignInFailed):
                return None  # deleted before it was read; nothing to show
            if _not_the_mails_fault(exc):
                raise
            self._log("error", "gmail " + label, f"Skipped mail {message_id}: {type(exc).__name__}: {exc}")
            return "skipped"
        if not isinstance(out, dict):
            return out  # None (your own mail) or "dropped"
        seen = self._seen_key(headers) if len(self.gmail) > 1 else ""
        if seen and self.state.get(seen, consistent=True):
            return None  # the same mail already came in through another of your accounts
        result = self._deliver(out)
        if result == FAILED:
            # Stop here without moving on: the next tick reads the same mail again (the inbox
            # ignores the ones it already has).
            raise NotKept("A message could not be delivered or kept for later.")
        if seen and result != REFUSED:
            self.state.put(seen, True, SEEN_TTL)
        return result

    def _mail_for_phone(self, label: str, message_id: str, message: dict, headers: dict, own: dict):
        """The message for the inbox; None for your own mail; "dropped" when the rules drop it."""
        name, address = gm.sender_of(headers)
        if address.lower() in {a for addresses in own.values() for a in addresses}:
            return None  # your own mail, from any of your accounts
        text = gm.summary(headers, message.get("snippet", ""))
        decision = rl.classify(self.rules, "gmail", name, text, "mail", message.get("labelIds", []),
                               gm.is_bulk(headers), address=address)
        if decision == rl.DROP:
            return "dropped"
        reply_to = gm.addresses(headers.get("reply-to", ""))
        if reply_to and gm.domain(reply_to[0]) != gm.domain(address):
            # A reply would go somewhere other than the sender's domain: say so where it is seen.
            text = f"Replies go to {reply_to[0]}\n{text}"
        account, answer_from = self._answer_as(label, headers, own)
        own_address = (own.get(account) or [""])[0]
        prefix = "gmail-" if label == gm.MAIN_ACCOUNT else f"gmail-{label}-"
        return {
            "id": (prefix + _SAFE_ID.sub("", message_id))[:64],
            "platform": "gmail",
            "chat": ((answer_from or label) if len(self.gmail) > 1 else "Email")[:200],
            "sender": gm.shown_sender(name, address),
            "text": text[:2000],
            "sentAt": int(message.get("internalDate") or self.clock() * 1000),
            "priority": decision,
            # This mailbox's thread id is only good for answering from this mailbox.
            "ref": gm.reply_ref(message if account == label else {}, headers, account,
                                answer_from if answer_from != own_address else ""),
        }

    def _answer_as(self, label: str, headers: dict, own: dict) -> tuple[str, str]:
        """(account, address) a reply goes out from: the one of your addresses the mail was sent to,
        in To before Cc (this account first), else the one Gmail delivered it to, else this
        account's own address. So the same mail sent to two of your accounts, shown once, is
        answered from the one it was addressed to, and mail to an alias from that alias."""
        accounts = [label] + [other for other in own if other != label]
        for field in ("to", "cc"):
            sent_to = {a.lower() for a in gm.addresses(headers.get(field, ""))}
            for account in accounts:
                for address in own.get(account, []):
                    if address in sent_to:
                        return account, address
        delivered = headers.get("delivered-to", "").lower()
        if delivered in own.get(label, []):
            return label, delivered
        return label, (own.get(label) or [""])[0]

    @staticmethod
    def _seen_key(headers: dict) -> str:
        message_id = headers.get("message-id", "").strip()
        return "gmail:seen:" + hashlib.sha256(message_id.encode()).hexdigest()[:32] if message_id else ""

    # ------------------------------------------------------------------ replies

    def _send_replies(self) -> dict:
        counts = {"sent": 0, "failed": 0, "retry": 0}
        for reply in self.inbox.pending_replies():
            if self._out_of_time():
                break
            key = reply["key"]
            done = "sent:" + key
            if self.state.get(done, consistent=True):
                # Sent last time, but telling the inbox failed. Report it again; never send twice.
                self.inbox.report(key, True)
                counts["sent"] += 1
                continue
            # Two ticks can overlap (a slow one and the next). Only the one holding the claim sends.
            claim = "sending:" + key
            if not self.state.claim(claim, CLAIM_TTL):
                continue
            if self.state.get(done, consistent=True):
                # The tick that held the claim a moment ago sent it after the first look above.
                self._release(claim)
                self.inbox.report(key, True)
                counts["sent"] += 1
                continue
            # When the first try was is kept: a later try first looks whether that one went out
            # after all (an answer lost on the way, or the run cut off), instead of sending twice.
            tried = "tried:" + key
            first_try = self.state.get(tried, consistent=True)
            if first_try is None:
                self.state.put(tried, self.clock(), SENT_TTL)
            try:
                ok, error, temporary = self._send_one(reply, first_try)
            except Exception as exc:  # noqa: BLE001  (one broken reply must not block the rest)
                self._log("error", "reply", f"Reply {key} could not be sent: {type(exc).__name__}: {exc}")
                ok, error, temporary = False, "Could not be sent.", False
            if ok:
                try:
                    self.state.put(done, True, SENT_TTL)
                except Exception as exc:  # noqa: BLE001
                    self._log("warning", "reply", f"Could not note reply {key} as sent: {exc}")
            self._release(claim)
            self.inbox.report(key, ok, error, temporary)
            counts["sent" if ok else ("retry" if temporary else "failed")] += 1
        return counts

    def _release(self, claim: str) -> None:
        try:
            self.state.delete(claim)
        except Exception:  # noqa: BLE001  (it runs out by itself)
            pass

    def _send_one(self, reply: dict, first_try: float | None = None) -> tuple[bool, str, bool]:
        """first_try: when an earlier try of this reply started, if there was one."""
        platform, ref, text = reply.get("platform"), reply.get("ref") or {}, reply.get("text", "")
        if platform == "slack" and self.slack:
            channel, thread_ts = ref.get("channel", ""), ref.get("thread_ts")
            posted = False
            if first_try is not None:
                try:
                    posted = self.slack.find_post(self._slack_me(), channel, text, thread_ts, first_try - POSTED_SKEW)
                except net.HttpError as exc:
                    if exc.temporary:
                        return False, f"Could not check whether it was already posted: {exc}", True
            ok, error, temporary = (True, "", False) if posted else self.slack.post(channel, text, thread_ts)
            if ok and thread_ts:
                try:
                    self._follow(channel, thread_ts)  # you wrote in it: follow it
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
            own = self._addresses_of(label, api)
            # Only an address the account can still send from (an alias may have been removed).
            sender = ref["from"].lower() if str(ref.get("from", "")).lower() in own else (own[0] if own else "")
            message_id = gm.reply_message_id(reply["key"], sender)
            if first_try is not None:
                try:
                    if api.find_message(message_id):
                        return True, "", False  # the earlier try went out; only its answer was lost
                except net.HttpError as exc:
                    if exc.temporary:
                        return False, f"Could not check whether it was already sent: {exc}", True
            thread_id = ref.get("threadId", "")
            if not thread_id and ref.get("messageId"):
                # Answered from another of your accounts than the one that showed it: that
                # account's own copy of the mail gives the thread to answer in.
                try:
                    found = api.find_message(ref["messageId"])
                    thread_id = str(found.get("threadId", "")) if found else ""
                except net.HttpError:
                    thread_id = ""
            return api.send(gm.build_reply(ref, text, sender, message_id), thread_id)
        return False, f"Replies to {platform} are not set up.", False

    def _log(self, level: str, where: str, error: str) -> None:
        self.log(json.dumps({"level": level, "where": where, "error": error}))


def _resume_point(start: str, found: list, done: int) -> str:
    """Where the next check goes on from once found[:done] is handled: the last history record whose
    mails are all handled (one record can add several), or start if there is none yet."""
    unfinished = found[done][1] if done < len(found) else None
    finished = [record for _, record in found[:done] if record != unfinished and record.isdigit()]
    return finished[-1] if finished else start


def _not_the_mails_fault(exc: Exception) -> bool:
    """Gmail busy or down, or the account's sign-in or access refused: any mail would fail the same
    way now, so it is tried again later instead of being skipped."""
    return isinstance(exc, net.HttpError) and (exc.temporary or isinstance(exc, gm.SignInFailed)
                                                 or exc.status in (401, 403))


def _clean(value):
    """Every text in a message made safe to send (see net.clean)."""
    if isinstance(value, str):
        return net.clean(value)
    if isinstance(value, dict):
        return {k: _clean(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_clean(v) for v in value]
    return value


def _response(status: int, body) -> dict:
    return {"statusCode": status, "headers": {"content-type": "application/json"}, "body": json.dumps(body)}

"""Tests for the messages service. Run from the messages folder:  python -m unittest discover -s tests -v"""

import copy
import json
import os
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import helpers  # noqa: E402  (sets up import paths)
from fakes import FakeGmailApi, FakeSlackApi  # noqa: E402
import gmail as gm  # noqa: E402
import handler  # noqa: E402
import net  # noqa: E402
import rules as rl  # noqa: E402
import slack as sl  # noqa: E402
from service import Service  # noqa: E402
from state import FileState  # noqa: E402

SECRET = "test-signing-secret"
BASE_RULES = rl.load_rules()


def rules(**changes):
    r = copy.deepcopy(BASE_RULES)
    r.update(changes)
    return r


def slack_rules(**changes):
    r = copy.deepcopy(BASE_RULES)
    r["slack"].update(changes)
    return r


def slack_request(payload: dict, secret=SECRET, age=0):
    body = json.dumps(payload)
    ts = int(time.time()) - age
    return {
        "rawPath": "/slack/events",
        "requestContext": {"http": {"method": "POST"}},
        "headers": {"X-Slack-Request-Timestamp": str(ts), "X-Slack-Signature": sl.sign(secret, body, ts)},
        "body": body,
    }


def slack_event(text="Can you check the deck?", user="U1", channel="D1", channel_type="im", event_id="Ev0001",
                ts="1799999990.000100", **extra):
    ev = {"type": "message", "user": user, "text": text, "channel": channel, "channel_type": channel_type,
          "ts": ts, **extra}
    return {"type": "event_callback", "event_id": event_id, "event": ev}


def channel_event(text, user="U2", ts="1799999991.000100", **extra):
    """A message in #general (C1)."""
    return slack_event(text, user=user, channel="C1", channel_type="channel", ts=ts,
                       event_id="Ev" + ts.replace(".", ""), **extra)


class PickyInbox(helpers.InProcessInbox):
    """The real inbox, plus switches: refuse some senders' messages (as the inbox refuses a bad
    message), answer every delivery with one status (a stale token is 401), or lose the next
    reports (a timeout after the inbox already did the work)."""

    def __init__(self, app):
        super().__init__(app)
        self.refuse = set()
        self.answer = 0
        self.report_fails = 0

    def deliver(self, message):
        if message.get("sender") in self.refuse:
            raise net.HttpError(400, {"error": "Refused."})
        if self.answer:
            raise net.HttpError(self.answer, {"error": "Missing or unknown token."})
        return super().deliver(message)

    def report(self, key, ok, error="", retry=False):
        if self.report_fails:
            self.report_fails -= 1
            raise net.HttpError(0, None, "inbox timed out")
        return super().report(key, ok, error, retry)


class FakeClock:
    def __init__(self, t=1_800_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


def all_phone_messages(app):
    """Every message for the phone, page by page (one page holds up to 100)."""
    out, after = [], ""
    while True:
        page = helpers.call(app, "GET", "/incoming", helpers.PHONE_TOKEN, query={"after": after, "limit": "100"})
        out += page["messages"]
        if not page["more"]:
            return out
        after = page["cursor"]


class FlakyState(FileState):
    """State whose queue can be made to fail, as if the state table were unreachable too."""

    def __init__(self):
        super().__init__(None)
        self.broken = False

    def put(self, key, value, ttl_seconds=None):
        if self.broken and key.startswith("queue:"):
            raise RuntimeError("state table unavailable")
        super().put(key, value, ttl_seconds)


class Base(unittest.TestCase):
    def setUp(self):
        self.inbox_app = helpers.new_inbox()
        self.inbox = PickyInbox(self.inbox_app)
        self.state = FlakyState()
        self.slack = FakeSlackApi(names={"U1": "Priya", "U2": "Marco", "C1": "general"})
        self.gmail = FakeGmailApi(None)
        self.logs = []
        self.make()

    def make(self, the_rules=None, slack=True, gmail=True, more_gmail=None):
        self.svc = Service(self.inbox, self.state, the_rules or BASE_RULES,
                           slack_api=self.slack if slack else None, slack_secret=SECRET if slack else "",
                           gmail_api=self.gmail if gmail else None, gmail_accounts=more_gmail, log=self.logs.append)

    def messages(self):
        return helpers.phone_messages(self.inbox_app)

    def slack_in(self, payload):
        return self.svc.handle_http(slack_request(payload))


# ---------------------------------------------------------------------- rules


class RulesTests(unittest.TestCase):
    def test_platform_defaults(self):
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "dm"), "now")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "group"), "later")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "mention"), "now")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "thread"), "now")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "broadcast"), "later")
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "A <a@x.com>", "hi", "mail", ["CATEGORY_PERSONAL"]), "later")

    def test_gmail_tabs_and_newsletters_are_dropped(self):
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "Shop", "sale", "mail", ["CATEGORY_PROMOTIONS"]), "drop")
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "News", "issue 4", "mail", [], bulk=True), "drop")

    def test_people_muted_and_urgent_words(self):
        r = rules(people=["mom"], muted=["noreply@"])
        self.assertEqual(rl.classify(r, "gmail", "Mom <mom@x.com>", "dinner", "mail", ["CATEGORY_PROMOTIONS"]), "now")
        self.assertEqual(rl.classify(r, "slack", "Bot <noreply@x.com>", "hi", "dm"), "drop")
        self.assertEqual(rl.classify(r, "gmail", "Landlord <l@x.com>", "Water off, call me", "mail"), "now")


class NetTests(unittest.TestCase):
    def test_json_goes_out_as_plain_utf8(self):
        got = {}

        class Catch(BaseHTTPRequestHandler):
            def do_POST(self):
                got["body"] = self.rfile.read(int(self.headers["content-length"]))
                self.send_response(200)
                self.send_header("content-type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"ok": true}')

            def log_message(self, *a):
                pass

        server = HTTPServer(("127.0.0.1", 0), Catch)
        threading.Thread(target=server.handle_request, daemon=True).start()
        reply = net.request("POST", f"http://127.0.0.1:{server.server_port}/x", json_body={"text": "会议 🙂"})
        server.server_close()
        self.assertEqual(reply, {"ok": True})
        self.assertIn("会议 🙂".encode("utf-8"), got["body"])


# ---------------------------------------------------------------------- slack


class SlackTests(Base):
    def test_signature_checks(self):
        body = '{"a":1}'
        ts = int(time.time())
        good = {"X-Slack-Request-Timestamp": str(ts), "X-Slack-Signature": sl.sign(SECRET, body, ts)}
        self.assertTrue(sl.verify(SECRET, good, body))
        self.assertFalse(sl.verify("other-secret", good, body))
        self.assertFalse(sl.verify(SECRET, good, body + " "))
        old = {"X-Slack-Request-Timestamp": str(ts - 600), "X-Slack-Signature": sl.sign(SECRET, body, ts - 600)}
        self.assertFalse(sl.verify(SECRET, old, body))
        self.assertFalse(sl.verify(SECRET, {}, body))

    def test_url_verification_and_health(self):
        r = self.svc.handle_http(slack_request({"type": "url_verification", "challenge": "abc123"}))
        self.assertEqual(json.loads(r["body"]), {"challenge": "abc123"})
        health = self.svc.handle_http({"rawPath": "/health", "requestContext": {"http": {"method": "GET"}}})
        self.assertEqual(json.loads(health["body"]), {"ok": True, "slack": True, "gmailAccounts": 1})

    def test_bad_signature_is_refused_and_nothing_delivered(self):
        r = self.slack_in_signed_wrong()
        self.assertEqual(r["statusCode"], 401)
        self.assertEqual(self.messages(), [])

    def slack_in_signed_wrong(self):
        return self.svc.handle_http(slack_request(slack_event(), secret="wrong"))

    def test_direct_message_comes_through_now(self):
        r = self.slack_in(slack_event("ping <@U2> about <https://x.example/doc|the doc>"))
        self.assertEqual(r["statusCode"], 200)
        [m] = self.messages()
        self.assertEqual((m["platform"], m["sender"], m["chat"], m["priority"]), ("slack", "Priya", "Direct message", "now"))
        self.assertEqual(m["text"], "ping @Marco about the doc (https://x.example/doc)")
        self.assertTrue(m["canReply"])

    def test_own_bot_edited_and_unmentioned_channel_messages_are_ignored(self):
        cases = [
            slack_event(user="UME", event_id="Ev1"),
            slack_event(bot_id="B1", event_id="Ev2"),
            slack_event(subtype="message_changed", event_id="Ev3"),
            slack_event(channel="C1", channel_type="channel", event_id="Ev4"),
        ]
        for payload in cases:
            self.assertEqual(self.slack_in(payload)["statusCode"], 200)
        self.assertEqual(self.messages(), [])

    def test_channel_mention_replies_in_a_thread(self):
        self.slack_in(slack_event("<@UME> can you review?", channel="C1", channel_type="channel"))
        [m] = self.messages()
        self.assertEqual((m["chat"], m["text"]), ("#general", "@UME can you review?"))
        helpers.phone_reply(self.inbox_app, m["key"], "Yes, after lunch")
        self.assertEqual(self.svc.tick()["replies"], {"sent": 1, "failed": 0, "retry": 0})
        self.assertEqual(self.slack.sent, [{"channel": "C1", "text": "Yes, after lunch", "thread_ts": "1799999990.000100"}])

    def test_slack_retries_do_not_duplicate(self):
        for _ in range(3):
            self.slack_in(slack_event())
        self.assertEqual(len(self.messages()), 1)

    def test_inbox_down_keeps_the_message_for_later(self):
        self.inbox.down = True
        r = self.slack_in(slack_event())
        self.assertEqual((r["statusCode"], json.loads(r["body"]).get("queued")), (200, "slack-Ev0001"))
        self.assertEqual(self.messages(), [])
        self.assertEqual(self.svc.tick()["queue"], {"sent": 0, "refused": 0, "waiting": 1})
        self.inbox.down = False
        self.assertEqual(self.svc.tick()["queue"], {"sent": 1, "refused": 0, "waiting": 0})
        self.assertEqual(len(self.messages()), 1)
        # Slack sending the same event again changes nothing, and the queue stays empty.
        self.slack_in(slack_event())
        self.assertEqual(len(self.messages()), 1)
        self.assertEqual(self.svc.tick()["queue"], {})

    def test_waiting_messages_go_out_oldest_first(self):
        self.inbox.down = True
        self.slack_in(slack_event("second", ts="1799999992.000100", event_id="EvB"))
        self.slack_in(slack_event("first", ts="1799999991.000100", event_id="EvA"))
        self.inbox.down = False
        self.svc.tick()
        self.assertEqual([m["text"] for m in self.messages()], ["first", "second"])

    def test_inbox_and_state_both_down_asks_slack_to_retry(self):
        self.inbox.down = self.state.broken = True
        self.assertEqual(self.slack_in(slack_event())["statusCode"], 503)
        self.inbox.down = self.state.broken = False
        self.assertEqual(self.slack_in(slack_event())["statusCode"], 200)
        self.assertEqual(len(self.messages()), 1)

    def test_message_the_inbox_refuses_is_skipped_not_retried(self):
        self.inbox.refuse = {"Priya"}
        r = self.slack_in(slack_event())
        self.assertEqual((r["statusCode"], "refused" in json.loads(r["body"])), (200, True))
        self.assertEqual(self.svc.tick()["queue"], {})

    def test_wrong_token_keeps_messages_until_it_is_fixed(self):
        # New tokens were made but the messages service still has the old one: nothing is lost.
        self.inbox.answer = 401
        self.assertIn("queued", json.loads(self.slack_in(slack_event())["body"]))
        self.assertEqual(self.svc.tick()["queue"], {"sent": 0, "refused": 0, "waiting": 1})
        self.inbox.answer = 0
        self.assertEqual(self.svc.tick()["queue"], {"sent": 1, "refused": 0, "waiting": 0})
        self.assertEqual(len(self.messages()), 1)

    def test_long_non_english_messages_and_emoji_fit(self):
        self.slack_in(slack_event("会议" * 1000, event_id="EvCJK1"))
        self.slack_in(slack_event("🙂" * 2000, event_id="EvEMO1"))
        self.assertEqual([len(m["text"]) for m in self.messages()], [2000, 2000])

    def test_failed_name_lookup_is_not_cached(self):
        # Slack could not say who U9 is: show the id this time, but look again next time.
        self.slack_in(slack_event(user="U9", event_id="EvA1"))
        self.assertEqual(self.messages()[-1]["sender"], "U9")
        self.slack.names["U9"] = "Dana"
        self.slack_in(slack_event(user="U9", event_id="EvA2"))
        self.assertEqual(self.messages()[-1]["sender"], "Dana")

    def test_slack_switched_off_without_secrets(self):
        self.make(slack=False)
        self.assertEqual(self.slack_in(slack_event())["statusCode"], 404)


class SlackThreadTests(Base):
    ROOT = "1799999980.000100"

    def test_replies_in_a_thread_you_started_come_through(self):
        self.slack_in(channel_event("Starting the release", user="UME", ts=self.ROOT))  # you, on your PC
        self.slack_in(channel_event("Build is green", ts="1799999981.000100", thread_ts=self.ROOT))
        [m] = self.messages()
        self.assertEqual((m["sender"], m["chat"], m["priority"]), ("Marco", "#general, thread", "now"))
        helpers.phone_reply(self.inbox_app, m["key"], "Ship it")
        self.svc.tick()
        self.assertEqual(self.slack.sent[-1], {"channel": "C1", "text": "Ship it", "thread_ts": self.ROOT})

    def test_replies_in_a_thread_you_wrote_in_come_through(self):
        self.slack_in(channel_event("+1", user="UME", ts="1799999981.000100", thread_ts=self.ROOT))
        self.slack_in(channel_event("Merged", ts="1799999982.000100", thread_ts=self.ROOT))
        self.assertEqual([m["text"] for m in self.messages()], ["Merged"])

    def test_threads_you_are_not_in_stay_quiet(self):
        self.slack_in(channel_event("Lunch?", ts="1799999981.000100", thread_ts=self.ROOT))
        self.assertEqual(self.messages(), [])

    def test_mentioned_in_a_thread_then_its_replies_come_through(self):
        self.slack_in(channel_event("<@UME> can you check?", user="U1", ts="1799999981.000100", thread_ts=self.ROOT))
        self.slack_in(channel_event("Also the logs", ts="1799999982.000100", thread_ts=self.ROOT))
        self.assertEqual([(m["sender"], m["priority"]) for m in self.messages()], [("Priya", "now"), ("Marco", "now")])

    def test_answering_from_the_phone_follows_the_thread(self):
        self.slack_in(channel_event("<!here> deploy at 5?", ts=self.ROOT))
        [m] = self.messages()
        self.assertEqual((m["priority"], m["text"]), ("later", "@here deploy at 5?"))
        helpers.phone_reply(self.inbox_app, m["key"], "Fine by me")
        self.svc.tick()
        self.assertEqual(self.slack.sent[-1]["thread_ts"], self.ROOT)
        self.slack_in(channel_event("Moved to 6", user="U1", ts="1799999985.000100", thread_ts=self.ROOT))
        self.assertEqual(self.messages()[-1]["sender"], "Priya")

    def test_a_keyword_does_not_follow_the_thread(self):
        # Slack follows threads you start, write in or are mentioned in; a keyword is not one of them.
        self.make(slack_rules(keywords=["release"]))
        self.slack_in(channel_event("release notes are up", ts=self.ROOT))
        self.slack_in(channel_event("typo on page 2", ts="1799999981.000100", thread_ts=self.ROOT))
        self.assertEqual([m["text"] for m in self.messages()], ["release notes are up"])

    def test_broadcasts_can_be_switched_off(self):
        self.make(slack_rules(broadcasts="drop"))
        self.slack_in(channel_event("<!channel> fire drill"))
        self.assertEqual(self.messages(), [])

    def test_keywords_count_as_mentions(self):
        self.make(slack_rules(keywords=["release"]))
        self.slack_in(channel_event("The Release is out", ts="1799999981.000100"))
        self.slack_in(channel_event("unreleased build", ts="1799999982.000100"))
        self.assertEqual([m["text"] for m in self.messages()], ["The Release is out"])

    def test_someone_elses_id_starting_like_yours_is_not_a_mention(self):
        self.slack_in(channel_event("<@UME2> hi"))
        self.assertEqual(self.messages(), [])

    def test_dm_thread_reply_goes_back_into_the_thread(self):
        self.slack_in(slack_event("and the slides?", ts="1799999981.000100", thread_ts=self.ROOT))
        [m] = self.messages()
        self.assertEqual(m["chat"], "Direct message, thread")
        helpers.phone_reply(self.inbox_app, m["key"], "Sending now")
        self.svc.tick()
        self.assertEqual(self.slack.sent[-1], {"channel": "D1", "text": "Sending now", "thread_ts": self.ROOT})

    def test_top_level_dm_reply_stays_top_level(self):
        self.slack_in(slack_event())
        helpers.phone_reply(self.inbox_app, self.messages()[0]["key"], "ok")
        self.svc.tick()
        self.assertIsNone(self.slack.sent[-1]["thread_ts"])

    def test_user_groups_and_channel_links_are_readable(self):
        self.slack_in(channel_event("<!subteam^S1|@design> see <#C1|>"))
        [m] = self.messages()
        self.assertEqual((m["text"], m["priority"]), ("@design see #general", "later"))


# ---------------------------------------------------------------------- gmail


class GmailTests(Base):
    def gmail_out(self):
        return self.svc.tick()["gmail"]["main"]

    def test_first_check_starts_from_now(self):
        self.gmail.add("Old <old@x.com>", "Old mail", "from before")
        self.assertEqual(self.gmail_out(), {"started": True})
        self.assertEqual(self.messages(), [])

    def test_new_mail_filtered_and_delivered(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "The technician comes Thursday at 10")
        self.gmail.add("Shop <deals@shop.com>", "50% off", "sale", labels=["CATEGORY_PROMOTIONS"])
        self.gmail.add("Weekly <news@x.com>", "Issue 12", "this week", extra_headers={"List-Unsubscribe": "<mailto:u@x.com>"})
        self.gmail.add("Bank <alerts@bank.com>", "Urgent: confirm a payment", "Was this you?")
        self.gmail.add("Me <me@example.com>", "Note to self", "my own mail")
        self.assertEqual(self.gmail_out(), {"delivered": 2, "dropped": 2})
        got = {m["sender"]: (m["priority"], m["text"], m["chat"]) for m in self.messages()}
        self.assertEqual(got["Landlord"], ("later", "Heater\nThe technician comes Thursday at 10", "Email"))
        self.assertEqual(got["Bank"][0], "now")
        # Nothing new: nothing delivered again.
        self.assertEqual(self.gmail_out(), {"delivered": 0, "dropped": 0})

    def test_inbox_down_keeps_mail_for_later(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.inbox.down = True
        self.assertEqual(self.gmail_out(), {"delivered": 0, "dropped": 0, "queued": 1})
        self.inbox.down = False
        out = self.svc.tick()
        self.assertEqual((out["queue"]["sent"], out["gmail"]["main"]), (1, {"delivered": 0, "dropped": 0}))
        self.assertEqual(len(self.messages()), 1)

    def test_mail_is_read_again_if_it_cannot_even_be_kept(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.inbox.down = self.state.broken = True
        self.assertIn("error", self.gmail_out())
        self.inbox.down = self.state.broken = False
        self.assertEqual(self.gmail_out(), {"delivered": 1, "dropped": 0})
        self.assertEqual(len(self.messages()), 1)

    def test_refused_mail_does_not_block_the_rest(self):
        self.svc.tick()
        self.gmail.add("Odd <odd@x.com>", "Broken", "x")
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.inbox.refuse = {"Odd"}
        self.assertEqual(self.gmail_out(), {"delivered": 1, "dropped": 0, "refused": 1})
        self.assertEqual(self.gmail_out(), {"delivered": 0, "dropped": 0})

    def test_mail_deleted_before_it_is_read_does_not_block_the_rest(self):
        self.svc.tick()
        gone = self.gmail.add("Spam <s@x.com>", "Hi", "x")
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.gmail.delete(gone)
        self.assertEqual(self.gmail_out(), {"delivered": 1, "dropped": 0})
        self.assertEqual(self.gmail_out(), {"delivered": 0, "dropped": 0})

    def test_wrong_token_keeps_mail_until_it_is_fixed(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.inbox.answer = 403
        self.assertEqual(self.gmail_out(), {"delivered": 0, "dropped": 0, "queued": 1})
        self.inbox.answer = 0
        self.svc.tick()
        self.assertEqual(len(self.messages()), 1)

    def test_long_backlog_goes_on_where_it_stopped(self):
        # 150 new mails at 0.6 s each do not fit in one tick. Each tick saves how far it got.
        clock = FakeClock(time.time())
        self.svc.clock = clock
        self.svc.tick()
        for n in range(150):
            self.gmail.add(f"Person {n} <p{n}@x.com>", f"Mail {n}", "hello")
        slow = self.gmail.get_message

        def get_message(message_id):
            clock.t += 0.6
            return slow(message_id)

        self.gmail.get_message = get_message
        key = self.deliver_and_reply()
        first = self.svc.tick()
        self.assertTrue(first["gmail"]["main"]["more"])
        self.assertEqual(first["replies"]["sent"], 1)  # replies go first, so a backlog never holds them
        self.assertEqual(helpers.phone_replies(self.inbox_app)[0]["messageKey"], key)
        for _ in range(3):
            if "more" not in self.svc.tick()["gmail"]["main"]:
                break
        senders = {m["sender"] for m in all_phone_messages(self.inbox_app) if m["platform"] == "gmail"}
        self.assertEqual(len(senders), 150)

    def deliver_and_reply(self):
        self.slack_in(slack_event())
        key = self.messages()[0]["key"]
        helpers.phone_reply(self.inbox_app, key, "On my way")
        return key

    def test_long_mail_thread_still_fits_and_threads(self):
        self.svc.tick()
        refs = " ".join(f"<ref{i}.{'x' * 40}@mail.example>" for i in range(200))  # about 12 KB
        self.gmail.add("Landlord <landlord@x.com>", "Re: Heater " + "é" * 120, "Thursday?",
                       extra_headers={"References": refs})
        self.assertEqual(self.gmail_out(), {"delivered": 1, "dropped": 0})
        [m] = self.messages()
        helpers.phone_reply(self.inbox_app, m["key"], "Thursday works.")
        self.assertEqual(self.svc.tick()["replies"]["sent"], 1)
        [sent] = self.gmail.box["sent"]
        self.assertEqual(sent["inReplyTo"], "<m1.me@example.com>")
        self.assertEqual(sent["subject"], "Re: Heater " + "é" * 120)
        ids = sent["references"].split()
        self.assertEqual((ids[0], ids[-1]), (refs.split()[0], "<m1.me@example.com>"))  # first and latest kept

    def test_history_too_old_restarts(self):
        self.svc.tick()

        def gone(_):
            raise gm.HistoryGone()

        self.gmail.new_message_ids = gone
        self.assertEqual(self.gmail_out(), {"restarted": True})

    def test_reply_goes_in_the_same_thread(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday ok?")
        self.svc.tick()
        [m] = self.messages()
        helpers.phone_reply(self.inbox_app, m["key"], "Thursday works.")
        self.assertEqual(self.svc.tick()["replies"]["sent"], 1)
        [sent] = self.gmail.box["sent"]
        self.assertEqual((sent["to"], sent["subject"], sent["text"]), ("landlord@x.com", "Re: Heater", "Thursday works."))
        self.assertEqual((sent["inReplyTo"], sent["from"]), ("<m1.me@example.com>", "me@example.com"))
        self.assertEqual(helpers.phone_replies(self.inbox_app)[0]["status"], "sent")

    def test_reply_subject_is_not_doubled(self):
        raw = gm.build_reply({"to": "a@x.com", "subject": "RE: Plans", "messageId": "<1@x>"}, "ok", "me@x.com")
        from email import message_from_bytes
        import base64
        self.assertEqual(message_from_bytes(base64.urlsafe_b64decode(raw))["Subject"], "RE: Plans")


class GmailAccountsTests(Base):
    def setUp(self):
        super().setUp()
        self.work = FakeGmailApi(None, "me.work@example.com")
        self.make(more_gmail={"work": self.work})
        self.svc.tick()  # both accounts start from now

    def test_each_account_is_checked_and_labelled(self):
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.work.add("Boss <boss@work.example>", "Rota", "Shift moved to 9")
        out = self.svc.tick()["gmail"]
        self.assertEqual(out, {"main": {"delivered": 1, "dropped": 0}, "work": {"delivered": 1, "dropped": 0}})
        got = {m["sender"]: m for m in self.messages()}
        # Both mailboxes number their mail the same way; the ids on the phone still differ.
        self.assertNotEqual(got["Landlord"]["id"], got["Boss"]["id"])
        self.assertEqual((got["Landlord"]["chat"], got["Boss"]["chat"]), ("me@example.com", "me.work@example.com"))

    def test_reply_goes_out_from_the_account_the_mail_came_to(self):
        self.work.add("Boss <boss@work.example>", "Rota", "Can you do Friday?")
        self.svc.tick()
        [m] = self.messages()
        helpers.phone_reply(self.inbox_app, m["key"], "Yes, Friday is fine.")
        self.svc.tick()
        self.assertEqual(self.gmail.box["sent"], [])
        [sent] = self.work.box["sent"]
        self.assertEqual((sent["from"], sent["to"], sent["text"]),
                         ("me.work@example.com", "boss@work.example", "Yes, Friday is fine."))

    def test_same_mail_in_two_accounts_shows_once(self):
        for box in (self.gmail, self.work):
            box.add("Team <team@x.com>", "Offsite", "Friday", extra_headers={"Message-ID": "<offsite-1@x.com>"})
        self.svc.tick()
        self.assertEqual(len(self.messages()), 1)

    def test_mail_between_your_own_accounts_is_skipped(self):
        self.gmail.add("Me at work <me.work@example.com>", "Note", "from my other account")
        self.svc.tick()
        self.assertEqual(self.messages(), [])

    def test_one_account_failing_does_not_stop_the_other(self):
        def broken(_):
            raise RuntimeError("token revoked")

        self.gmail.new_message_ids = broken
        self.work.add("Boss <boss@work.example>", "Rota", "Shift moved")
        out = self.svc.tick()["gmail"]
        self.assertIn("error", out["main"])
        self.assertEqual(out["work"], {"delivered": 1, "dropped": 0})

    def test_reply_to_an_account_no_longer_connected(self):
        self.work.add("Boss <boss@work.example>", "Rota", "Shift moved")
        self.svc.tick()
        helpers.phone_reply(self.inbox_app, self.messages()[0]["key"], "ok")
        self.make()  # the work account was removed
        self.svc.tick()
        r = helpers.phone_replies(self.inbox_app)[0]
        self.assertEqual(r["status"], "failed")
        self.assertIn("no longer connected", r["error"])

    def test_accounts_from_secrets(self):
        secrets = {"gmail-client-id": "id", "gmail-client-secret": "s", "gmail-refresh-token": "r1",
                   "gmail-refresh-token-work": "r2", "gmail-refresh-token-school": "r3",
                   "gmail-refresh-token-Bad_Label": "r4", "gmail-refresh-token-empty": ""}
        self.assertEqual(list(handler.gmail_accounts(secrets)), ["main", "school", "work"])
        self.assertEqual(handler.gmail_accounts({"gmail-refresh-token": "r1"}), {})  # no OAuth client
        self.assertEqual(list(handler.gmail_accounts({**secrets, "gmail-refresh-token": ""})), ["school", "work"])


# ---------------------------------------------------------------------- replies


class ReplyTests(Base):
    def deliver_slack(self, channel="D1", event_id="Ev0001"):
        self.slack_in(slack_event(channel=channel, event_id=event_id))
        return next(m["key"] for m in self.messages() if m["id"] == "slack-" + event_id)

    def test_permanent_failure_is_reported_to_the_phone(self):
        key = self.deliver_slack(channel="FAIL")
        helpers.phone_reply(self.inbox_app, key, "hello")
        self.assertEqual(self.svc.tick()["replies"]["failed"], 1)
        r = helpers.phone_replies(self.inbox_app)[0]
        self.assertEqual((r["status"], r["error"]), ("failed", "channel_not_found"))

    def test_temporary_failure_stays_pending(self):
        key = self.deliver_slack(channel="BUSY")
        helpers.phone_reply(self.inbox_app, key, "hello")
        self.assertEqual(self.svc.tick()["replies"]["retry"], 1)
        self.assertEqual(helpers.phone_replies(self.inbox_app)[0]["status"], "pending")

    def test_reply_to_platform_not_set_up(self):
        key = self.deliver_slack()
        helpers.phone_reply(self.inbox_app, key, "hello")
        self.make(slack=False)
        self.svc.tick()
        r = helpers.phone_replies(self.inbox_app)[0]
        self.assertEqual(r["status"], "failed")
        self.assertIn("not set up", r["error"])

    def test_one_platform_failing_does_not_stop_the_other(self):
        def broken(_):
            raise RuntimeError("gmail down")

        self.svc.tick()
        self.gmail.new_message_ids = broken
        key = self.deliver_slack()
        helpers.phone_reply(self.inbox_app, key, "hello")
        out = self.svc.tick()
        self.assertIn("error", out["gmail"]["main"])
        self.assertEqual(out["replies"]["sent"], 1)

    def test_overlapping_ticks_send_a_reply_once(self):
        key = self.deliver_slack()
        helpers.phone_reply(self.inbox_app, key, "hello")
        reply_key = helpers.phone_replies(self.inbox_app)[0]["key"]
        # Another tick is sending this reply right now: this one leaves it alone.
        self.assertTrue(self.state.claim("sending:" + reply_key, 90))
        self.assertEqual(self.svc.tick()["replies"], {"sent": 0, "failed": 0, "retry": 0})
        self.assertEqual(self.slack.sent, [])
        self.state.delete("sending:" + reply_key)
        self.assertEqual(self.svc.tick()["replies"]["sent"], 1)
        self.assertEqual(len(self.slack.sent), 1)

    def test_slack_names_survive_a_network_error(self):
        api = sl.SlackApi("xoxp-test")
        original = net.request

        def down(*args, **kwargs):
            raise net.HttpError(0, None, "no answer")

        net.request = down
        try:
            self.assertEqual((api.user_name("U7"), api.channel_name("C7")), ("U7", "C7"))
        finally:
            net.request = original

    def test_reply_is_never_sent_twice_when_the_report_is_lost(self):
        key = self.deliver_slack()
        helpers.phone_reply(self.inbox_app, key, "hello")
        self.inbox.report_fails = 1
        self.assertIn("error", self.svc.tick()["replies"])
        self.assertEqual(self.svc.tick()["replies"]["sent"], 1)
        self.assertEqual(len(self.slack.sent), 1)
        self.assertEqual(helpers.phone_replies(self.inbox_app)[0]["status"], "sent")

    def test_a_broken_reply_does_not_hold_up_the_others(self):
        original = self.slack.post

        def post(channel, text, thread_ts=None):
            if channel == "D9":
                raise ValueError("unexpected answer from Slack")
            return original(channel, text, thread_ts)

        self.slack.post = post
        broken = self.deliver_slack(channel="D9", event_id="Ev0009")
        fine = self.deliver_slack(channel="D1", event_id="Ev0001")
        helpers.phone_reply(self.inbox_app, broken, "first", reply_id="reply-0000001")
        helpers.phone_reply(self.inbox_app, fine, "second", reply_id="reply-0000002")
        self.assertEqual(self.svc.tick()["replies"], {"sent": 1, "failed": 1, "retry": 0})
        self.assertEqual([s["text"] for s in self.slack.sent], ["second"])

    def test_mail_without_an_address_cannot_be_answered(self):
        self.svc.tick()
        self.gmail.add("", "No sender", "x")
        self.svc.tick()
        helpers.phone_reply(self.inbox_app, self.messages()[0]["key"], "hi")
        self.svc.tick()
        r = helpers.phone_replies(self.inbox_app)[0]
        self.assertEqual((r["status"], r["error"]), ("failed", "No address to reply to."))


if __name__ == "__main__":
    unittest.main()

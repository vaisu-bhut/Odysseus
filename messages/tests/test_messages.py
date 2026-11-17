"""Tests for the messages service. Run from the messages folder:  python -m unittest discover -s tests -v"""

import copy
import json
import os
import sys
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import helpers  # noqa: E402  (sets up import paths)
from fakes import FakeGmailApi, FakeSlackApi  # noqa: E402
import gmail as gm  # noqa: E402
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


def slack_request(payload: dict, secret=SECRET, age=0):
    body = json.dumps(payload)
    ts = int(time.time()) - age
    return {
        "rawPath": "/slack/events",
        "requestContext": {"http": {"method": "POST"}},
        "headers": {"X-Slack-Request-Timestamp": str(ts), "X-Slack-Signature": sl.sign(secret, body, ts)},
        "body": body,
    }


def slack_event(text="Can you check the deck?", user="U1", channel="D1", channel_type="im", event_id="Ev0001", **extra):
    ev = {"type": "message", "user": user, "text": text, "channel": channel, "channel_type": channel_type,
          "ts": "1799999990.000100", **extra}
    return {"type": "event_callback", "event_id": event_id, "event": ev}


class Base(unittest.TestCase):
    def setUp(self):
        self.inbox_app = helpers.new_inbox()
        self.inbox = helpers.InProcessInbox(self.inbox_app)
        self.state = FileState(None)
        self.slack = FakeSlackApi(names={"U1": "Priya", "U2": "Marco", "C1": "general"})
        self.gmail = FakeGmailApi(None)
        self.logs = []
        self.make()

    def make(self, the_rules=None, slack=True, gmail=True):
        self.svc = Service(self.inbox, self.state, the_rules or BASE_RULES,
                           slack_api=self.slack if slack else None, slack_secret=SECRET if slack else "",
                           gmail_api=self.gmail if gmail else None, log=self.logs.append)

    def messages(self):
        return helpers.phone_messages(self.inbox_app)


# ---------------------------------------------------------------------- rules


class RulesTests(unittest.TestCase):
    def test_platform_defaults(self):
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "dm"), "now")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "group"), "later")
        self.assertEqual(rl.classify(BASE_RULES, "slack", "Priya", "hi", "mention"), "now")
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "A <a@x.com>", "hi", "mail", ["CATEGORY_PERSONAL"]), "later")

    def test_gmail_tabs_and_newsletters_are_dropped(self):
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "Shop", "sale", "mail", ["CATEGORY_PROMOTIONS"]), "drop")
        self.assertEqual(rl.classify(BASE_RULES, "gmail", "News", "issue 4", "mail", [], bulk=True), "drop")

    def test_people_muted_and_urgent_words(self):
        r = rules(people=["mom"], muted=["noreply@"])
        self.assertEqual(rl.classify(r, "gmail", "Mom <mom@x.com>", "dinner", "mail", ["CATEGORY_PROMOTIONS"]), "now")
        self.assertEqual(rl.classify(r, "slack", "Bot <noreply@x.com>", "hi", "dm"), "drop")
        self.assertEqual(rl.classify(r, "gmail", "Landlord <l@x.com>", "Water off, call me", "mail"), "now")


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

    def test_url_verification(self):
        r = self.svc.handle_http(slack_request({"type": "url_verification", "challenge": "abc123"}))
        self.assertEqual(json.loads(r["body"]), {"challenge": "abc123"})

    def test_bad_signature_is_refused_and_nothing_delivered(self):
        r = self.svc.handle_http(slack_request(slack_event(), secret="wrong"))
        self.assertEqual(r["statusCode"], 401)
        self.assertEqual(self.messages(), [])

    def test_direct_message_comes_through_now(self):
        r = self.svc.handle_http(slack_request(slack_event("ping <@U2> about <https://x.example/doc|the doc>")))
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
            self.assertEqual(self.svc.handle_http(slack_request(payload))["statusCode"], 200)
        self.assertEqual(self.messages(), [])

    def test_channel_mention_replies_in_a_thread(self):
        self.svc.handle_http(slack_request(slack_event("<@UME> can you review?", channel="C1", channel_type="channel")))
        [m] = self.messages()
        self.assertEqual((m["chat"], m["text"]), ("#general", "@UME can you review?"))
        helpers.phone_reply(self.inbox_app, m["key"], "Yes, after lunch")
        self.assertEqual(self.svc.tick()["replies"], {"sent": 1, "failed": 0, "retry": 0})
        self.assertEqual(self.slack.sent, [{"channel": "C1", "text": "Yes, after lunch", "thread_ts": "1799999990.000100"}])

    def test_slack_retries_do_not_duplicate(self):
        for _ in range(3):
            self.svc.handle_http(slack_request(slack_event()))
        self.assertEqual(len(self.messages()), 1)

    def test_inbox_down_asks_slack_to_retry(self):
        self.inbox.down = True
        self.assertEqual(self.svc.handle_http(slack_request(slack_event()))["statusCode"], 503)
        self.inbox.down = False
        self.assertEqual(self.svc.handle_http(slack_request(slack_event()))["statusCode"], 200)
        self.assertEqual(len(self.messages()), 1)

    def test_failed_name_lookup_is_not_cached(self):
        # Slack could not say who U9 is: show the id this time, but look again next time.
        self.svc.handle_http(slack_request(slack_event(user="U9", event_id="EvA1")))
        self.assertEqual(self.messages()[-1]["sender"], "U9")
        self.slack.names["U9"] = "Dana"
        self.svc.handle_http(slack_request(slack_event(user="U9", event_id="EvA2")))
        self.assertEqual(self.messages()[-1]["sender"], "Dana")

    def test_slack_switched_off_without_secrets(self):
        self.make(slack=False)
        self.assertEqual(self.svc.handle_http(slack_request(slack_event()))["statusCode"], 404)


# ---------------------------------------------------------------------- gmail


class GmailTests(Base):
    def test_first_check_starts_from_now(self):
        self.gmail.add("Old <old@x.com>", "Old mail", "from before")
        self.assertEqual(self.svc.tick()["gmail"], {"started": True})
        self.assertEqual(self.messages(), [])

    def test_new_mail_filtered_and_delivered(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "The technician comes Thursday at 10")
        self.gmail.add("Shop <deals@shop.com>", "50% off", "sale", labels=["CATEGORY_PROMOTIONS"])
        self.gmail.add("Weekly <news@x.com>", "Issue 12", "this week", extra_headers={"List-Unsubscribe": "<mailto:u@x.com>"})
        self.gmail.add("Bank <alerts@bank.com>", "Urgent: confirm a payment", "Was this you?")
        self.gmail.add("Me <me@example.com>", "Note to self", "my own mail")
        self.assertEqual(self.svc.tick()["gmail"], {"delivered": 2, "dropped": 2})
        got = {m["sender"]: (m["priority"], m["text"]) for m in self.messages()}
        self.assertEqual(got["Landlord"], ("later", "Heater\nThe technician comes Thursday at 10"))
        self.assertEqual(got["Bank"][0], "now")
        # Nothing new: nothing delivered again.
        self.assertEqual(self.svc.tick()["gmail"], {"delivered": 0, "dropped": 0})

    def test_failed_delivery_is_read_again_next_time(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday")
        self.inbox.down = True
        self.assertIn("error", self.svc.tick()["gmail"])
        self.inbox.down = False
        self.assertEqual(self.svc.tick()["gmail"], {"delivered": 1, "dropped": 0})
        self.assertEqual(len(self.messages()), 1)

    def test_history_too_old_restarts(self):
        self.svc.tick()

        def gone(_):
            raise gm.HistoryGone()

        self.gmail.new_message_ids = gone
        self.assertEqual(self.svc.tick()["gmail"], {"restarted": True})

    def test_reply_goes_in_the_same_thread(self):
        self.svc.tick()
        self.gmail.add("Landlord <landlord@x.com>", "Heater", "Thursday ok?")
        self.svc.tick()
        [m] = self.messages()
        helpers.phone_reply(self.inbox_app, m["key"], "Thursday works.")
        self.assertEqual(self.svc.tick()["replies"]["sent"], 1)
        [sent] = self.gmail.box["sent"]
        self.assertEqual((sent["to"], sent["subject"], sent["text"]), ("landlord@x.com", "Re: Heater", "Thursday works."))
        self.assertEqual(sent["inReplyTo"], "<m1@mail.example>")
        self.assertEqual(helpers.phone_replies(self.inbox_app)[0]["status"], "sent")

    def test_reply_subject_is_not_doubled(self):
        raw = gm.build_reply({"to": "a@x.com", "subject": "RE: Plans", "messageId": "<1@x>"}, "ok", "me@x.com")
        from email import message_from_bytes
        import base64
        self.assertEqual(message_from_bytes(base64.urlsafe_b64decode(raw))["Subject"], "RE: Plans")


# ---------------------------------------------------------------------- replies


class ReplyTests(Base):
    def deliver_slack(self, channel="D1"):
        self.svc.handle_http(slack_request(slack_event(channel=channel)))
        return self.messages()[-1]["key"]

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
        self.assertIn("error", out["gmail"])
        self.assertEqual(out["replies"]["sent"], 1)


if __name__ == "__main__":
    unittest.main()

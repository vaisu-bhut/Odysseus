"""Tests for the world -> phone direction: delivery, the phone's inbox, and replies.
Run from the server folder:  python -m unittest discover -s tests -v"""

import hashlib
import json
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from handler import App  # noqa: E402
from store import FileStore  # noqa: E402

PHONE = "phone-token-two-way-0001"
DESK = "desk-token-two-way-0002"
SERVICE = "service-token-two-way-0003"
TOKENS = {
    hashlib.sha256(PHONE.encode()).hexdigest(): {"device": "phone", "scopes": ["send", "inbox", "reply"]},
    hashlib.sha256(DESK.encode()).hexdigest(): {"device": "desktop", "scopes": ["read", "manage"]},
    hashlib.sha256(SERVICE.encode()).hexdigest(): {"device": "messages", "scopes": ["deliver", "outbox"]},
}


class Clock:
    def __init__(self, t=1_800_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


def event(method, path, token=None, body=None, query=None):
    return {
        "rawPath": path,
        "requestContext": {"http": {"method": method}},
        "headers": {"Authorization": f"Bearer {token}"} if token else {},
        "queryStringParameters": query,
        "body": json.dumps(body) if isinstance(body, (dict, list)) else body,
    }


def slack_message(msg_id="slack-Ev000001", text="Can you look at the deck?", priority="now", ref=True):
    body = {
        "id": msg_id,
        "platform": "slack",
        "chat": "Direct message",
        "sender": "Priya",
        "text": text,
        "sentAt": 1_799_999_990_000,
        "priority": priority,
    }
    if ref:
        body["ref"] = {"channel": "D123", "ts": "1799999990.000100"}
    return body


class TwoWayTests(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.app = App(FileStore(None), TOKENS, ttl_days=30, clock=self.clock)

    def call(self, *args, **kwargs):
        r = self.app.handle(event(*args, **kwargs))
        return r["statusCode"], (json.loads(r["body"]) if r["body"] else None)

    def deliver(self, **kwargs):
        return self.call("POST", "/deliver", SERVICE, slack_message(**kwargs))

    # ---------------------------------------------------------------- delivery

    def test_delivered_message_reaches_the_phone_without_its_reply_reference(self):
        status, body = self.deliver()
        self.assertEqual(status, 201)
        status, page = self.call("GET", "/incoming", PHONE)
        self.assertEqual(status, 200)
        [msg] = page["messages"]
        self.assertEqual((msg["platform"], msg["sender"], msg["priority"]), ("slack", "Priya", "now"))
        self.assertTrue(msg["canReply"])
        self.assertNotIn("ref", msg)

    def test_same_message_delivered_twice_is_stored_once(self):
        self.deliver()
        self.clock.t += 3
        status, _ = self.deliver()
        self.assertEqual(status, 200)
        self.assertEqual(len(self.call("GET", "/incoming", PHONE)[1]["messages"]), 1)

    def test_delivery_validation(self):
        bad = [
            {"platform": "Slack!"},
            {"priority": "urgent"},
            {"sender": ""},
            {"text": ""},
            {"sentAt": "now"},
            {"ref": "not an object"},
            {"ref": {"x": "y" * 3000}},
            {"url": "http://insecure.example"},
        ]
        for change in bad:
            body = {**slack_message(), **change}
            status, _ = self.call("POST", "/deliver", SERVICE, body)
            self.assertEqual(status, 400, change)

    def test_same_id_in_another_box_is_not_mistaken_for_it(self):
        # A note to the PC, a Slack message and a reply that happen to share an id are three records.
        self.assertEqual(self.call("POST", "/messages", PHONE, {"id": "shared-000001", "text": "note to PC", "createdAt": 1})[0], 201)
        status, body = self.deliver(msg_id="shared-000001")
        self.assertEqual(status, 201)
        self.assertEqual([m["text"] for m in self.call("GET", "/incoming", PHONE)[1]["messages"]], ["Can you look at the deck?"])
        reply = {"id": "shared-000001", "messageKey": body["message"]["key"], "text": "On it"}
        self.assertEqual(self.call("POST", "/replies", PHONE, reply)[0], 201)
        self.assertEqual([r["text"] for r in self.call("GET", "/replies/pending", SERVICE)[1]["replies"]], ["On it"])

    def test_phone_and_pc_inboxes_stay_separate(self):
        self.deliver()
        self.call("POST", "/messages", PHONE, {"id": "note-0000001", "text": "note to PC", "createdAt": 1})
        pc = self.call("GET", "/messages", DESK)[1]["messages"]
        phone = self.call("GET", "/incoming", PHONE)[1]["messages"]
        self.assertEqual([m["text"] for m in pc], ["note to PC"])
        self.assertEqual([m["platform"] for m in phone], ["slack"])

    # ---------------------------------------------------------------- scopes

    def test_each_token_only_does_its_job(self):
        self.assertEqual(self.call("POST", "/deliver", PHONE, slack_message())[0], 403)
        self.assertEqual(self.call("POST", "/deliver", DESK, slack_message())[0], 403)
        self.assertEqual(self.call("GET", "/incoming", DESK)[0], 403)
        self.assertEqual(self.call("GET", "/incoming", SERVICE)[0], 403)
        self.assertEqual(self.call("GET", "/replies/pending", PHONE)[0], 403)
        self.assertEqual(self.call("POST", "/replies", SERVICE, {"id": "r-0000001", "messageKey": "x", "text": "x"})[0], 403)

    # ---------------------------------------------------------------- replies

    def test_reply_round_trip(self):
        key = self.deliver()[1]["message"]["key"]
        status, body = self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        self.assertEqual(status, 201)
        self.assertEqual(body["reply"]["status"], "pending")

        pending = self.call("GET", "/replies/pending", SERVICE)[1]["replies"]
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0]["ref"], {"channel": "D123", "ts": "1799999990.000100"})
        self.assertEqual(pending[0]["platform"], "slack")

        rkey = pending[0]["key"]
        self.assertEqual(self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": True})[0], 200)
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE)[1]["replies"], [])
        mine = self.call("GET", "/replies", PHONE)[1]["replies"]
        self.assertEqual(mine[0]["status"], "sent")
        self.assertNotIn("ref", mine[0])

    def test_reply_resent_with_same_id_is_stored_once(self):
        key = self.deliver()[1]["message"]["key"]
        body = {"id": "reply-000001", "messageKey": key, "text": "On it"}
        self.call("POST", "/replies", PHONE, body)
        self.clock.t += 2
        status, _ = self.call("POST", "/replies", PHONE, body)
        self.assertEqual(status, 200)
        self.assertEqual(len(self.call("GET", "/replies/pending", SERVICE)[1]["replies"]), 1)

    def test_temporary_failures_retry_then_give_up(self):
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        rkey = self.call("GET", "/replies/pending", SERVICE)[1]["replies"][0]["key"]
        for _ in range(4):
            self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": False, "retry": True, "error": "Slack is busy"})
            self.assertEqual(len(self.call("GET", "/replies/pending", SERVICE)[1]["replies"]), 1)
        self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": False, "retry": True, "error": "Slack is busy"})
        mine = self.call("GET", "/replies", PHONE)[1]["replies"][0]
        self.assertEqual((mine["status"], mine["error"]), ("failed", "Slack is busy"))

    def test_permanent_failure_and_double_report(self):
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        rkey = self.call("GET", "/replies/pending", SERVICE)[1]["replies"][0]["key"]
        self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": False, "error": "channel_not_found"})
        # A late "ok" for a reply already marked failed does not change it.
        _, body = self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": True})
        self.assertEqual(body["reply"]["status"], "failed")

    def test_a_late_retry_report_cannot_undo_a_sent_reply(self):
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        rkey = self.call("GET", "/replies/pending", SERVICE)[1]["replies"][0]["key"]
        store = self.app.store

        def read_then_the_other_report_lands(k, box):
            found = FileStore.get(store, k, box)
            if box == "replies":
                del store.get  # only this once
                # Two checks overlapped: the other one's "sent" lands between this read and its write.
                self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": True})
            return found

        store.get = read_then_the_other_report_lands
        status, body = self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": False, "retry": True, "error": "Slack is busy"})
        self.assertEqual((status, body["reply"]["status"]), (200, "sent"))  # what is stored, not the lost write
        self.assertEqual(self.call("GET", "/replies", PHONE)[1]["replies"][0]["status"], "sent")
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE)[1]["replies"], [])

    def test_a_sent_report_lands_even_when_a_retry_report_got_in_first(self):
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        rkey = self.call("GET", "/replies/pending", SERVICE)[1]["replies"][0]["key"]
        store = self.app.store

        def read_then_the_other_report_lands(k, box):
            found = FileStore.get(store, k, box)
            if box == "replies":
                del store.get  # only this once
                # Two checks overlapped: the other one's "try again" lands between this read and its write.
                self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": False, "retry": True, "error": "Slack is busy"})
            return found

        store.get = read_then_the_other_report_lands
        status, body = self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": True})
        self.assertEqual((status, body["reply"]["status"]), (200, "sent"))  # "sent" wins, never left waiting
        self.assertEqual(self.call("GET", "/replies", PHONE)[1]["replies"][0]["status"], "sent")
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE)[1]["replies"], [])

    def test_reply_needs_a_live_answerable_message(self):
        no_ref = self.deliver(msg_id="gmail-00000001", ref=False)[1]["message"]["key"]
        self.assertEqual(self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": no_ref, "text": "x"})[0], 400)
        missing = "1800000000000_nothere-01"
        self.assertEqual(self.call("POST", "/replies", PHONE, {"id": "reply-000002", "messageKey": missing, "text": "x"})[0], 404)
        key = self.deliver()[1]["message"]["key"]
        self.clock.t += 31 * 86400
        self.assertEqual(self.call("POST", "/replies", PHONE, {"id": "reply-000003", "messageKey": key, "text": "x"})[0], 404)

    def test_result_for_unknown_reply(self):
        self.assertEqual(self.call("POST", "/replies/1800000000000_unknown-01/result", SERVICE, {"ok": True})[0], 404)

    def test_waiting_reply_is_found_behind_many_old_ones(self):
        # 1,050 replies already sent earlier this month, then a new one: it must still go out.
        for n in range(1050):
            self.app.store.save({"key": f"1799990000{n:03d}_old-reply-{n:05d}", "id": f"old-reply-{n:05d}",
                                 "messageKey": "1799990000000_x-0000001", "platform": "slack", "text": "old",
                                 "status": "sent", "createdAt": 1, "expiresAt": 9_999_999_999}, "replies")
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        pending = self.call("GET", "/replies/pending", SERVICE)[1]["replies"]
        self.assertEqual([r["text"] for r in pending], ["On it"])

    def test_settled_replies_leave_the_outbox(self):
        key = self.deliver()[1]["message"]["key"]
        self.call("POST", "/replies", PHONE, {"id": "reply-000001", "messageKey": key, "text": "On it"})
        rkey = self.call("GET", "/replies/pending", SERVICE)[1]["replies"][0]["key"]
        self.assertEqual(len(self.app.store.list_after("", 100, "outbox")[0]), 1)
        self.call("POST", f"/replies/{rkey}/result", SERVICE, {"ok": True})
        self.assertEqual(self.app.store.list_after("", 100, "outbox")[0], [])

    def test_phone_resending_a_reply_repairs_a_lost_outbox_entry(self):
        key = self.deliver()[1]["message"]["key"]
        body = {"id": "reply-000001", "messageKey": key, "text": "On it"}
        rkey = self.call("POST", "/replies", PHONE, body)[1]["reply"]["key"]
        self.app.store.delete(rkey, "outbox")  # as if the server stopped between the two writes
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE)[1]["replies"], [])
        self.call("POST", "/replies", PHONE, body)  # the phone did not hear back, so it sends again
        self.assertEqual(len(self.call("GET", "/replies/pending", SERVICE)[1]["replies"]), 1)

    def test_old_single_box_files_still_load(self):
        import tempfile

        path = os.path.join(tempfile.mkdtemp(), "inbox.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump({"messages": [{"key": "1800000000000_old-0000001", "id": "old-0000001", "text": "kept",
                                      "createdAt": 1, "receivedAt": 1, "device": "phone",
                                      "expiresAt": 9_999_999_999}], "ids": {"old-0000001": "1800000000000_old-0000001"}}, f)
        app = App(FileStore(path), TOKENS, clock=self.clock)
        listed = json.loads(app.handle(event("GET", "/messages", DESK))["body"])
        self.assertEqual([m["text"] for m in listed["messages"]], ["kept"])

    def test_old_ids_still_count_but_only_for_their_own_box(self):
        import tempfile

        path = os.path.join(tempfile.mkdtemp(), "inbox.json")
        slack = {"key": "1800000000000_slack-Ev000001", "id": "slack-Ev000001", "platform": "slack", "chat": "Direct message",
                 "sender": "Priya", "text": "Lunch?", "sentAt": 1, "receivedAt": 1, "priority": "now",
                 "expiresAt": 9_999_999_999}
        with open(path, "w", encoding="utf-8") as f:
            # ids from before they were kept per box; the second one's note was dismissed.
            json.dump({"boxes": {"phone": [slack]},
                       "ids": {"slack-Ev000001": slack["key"], "note-gone-0001": "1799999999000_note-gone-0001"}}, f)
        app = App(FileStore(path), TOKENS, clock=self.clock)

        def status(method, path_, token, body):
            return app.handle(event(method, path_, token, body))["statusCode"]

        self.assertEqual(status("POST", "/deliver", SERVICE, slack_message()), 200)  # still seen in its own box
        self.assertEqual(status("POST", "/messages", PHONE, {"id": "slack-Ev000001", "text": "note", "createdAt": 1}), 201)
        self.assertEqual(status("POST", "/messages", PHONE, {"id": "note-gone-0001", "text": "late retry", "createdAt": 1}), 200)
        self.assertEqual(status("POST", "/deliver", SERVICE, slack_message(msg_id="note-gone-0001")), 201)
        with open(path, encoding="utf-8") as f:
            self.assertIn("phone#slack-Ev000001", json.load(f)["ids"])


if __name__ == "__main__":
    unittest.main()

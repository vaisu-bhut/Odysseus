"""DynamoStore (the AWS storage) against an in-memory stand-in table, so it runs without AWS.
Run from the server folder:  python -m unittest discover -s tests -v"""

import hashlib
import json
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "src"))
sys.path.insert(0, HERE)

import fake_dynamo  # noqa: E402  (installs boto3/botocore stand-ins when boto3 is not installed)
from botocore.exceptions import ClientError  # noqa: E402
from handler import App  # noqa: E402
from store import INBOX, PHONE, REPLIES, DynamoStore, FileStore  # noqa: E402

PHONE_TOKEN = "phone-token-dynamo-0001"
SERVICE_TOKEN = "service-token-dynamo-0002"
DESK_TOKEN = "desk-token-dynamo-0003"
TOKENS = {
    hashlib.sha256(PHONE_TOKEN.encode()).hexdigest(): {"device": "phone", "scopes": ["send", "inbox", "reply"]},
    hashlib.sha256(SERVICE_TOKEN.encode()).hexdigest(): {"device": "messages", "scopes": ["deliver", "outbox"]},
    hashlib.sha256(DESK_TOKEN.encode()).hexdigest(): {"device": "desktop", "scopes": ["read", "manage"]},
}


def new_store():
    store = DynamoStore.__new__(DynamoStore)  # skip boto3.resource(); the table is the stand-in
    store.table = fake_dynamo.FakeTable()
    return store


def item(key="1800000000000_slack-Ev000001", msg_id="slack-Ev000001"):
    return {"key": key, "id": msg_id, "text": "Are you coming tonight?", "receivedAt": 1_800_000_000_000,
            "expiresAt": 1_802_592_000, "ref": {"channel": "D1"}}


class DynamoStoreTests(unittest.TestCase):
    def setUp(self):
        self.store = new_store()
        self.table = self.store.table

    def test_same_id_is_stored_once(self):
        first, created = self.store.put_once(item(), PHONE)
        self.assertTrue(created)
        again, created = self.store.put_once(item(key="1800000000005_slack-Ev000001"), PHONE)
        self.assertFalse(created)
        self.assertEqual((again["key"], again["text"], again["ref"]), (first["key"], first["text"], {"channel": "D1"}))

    def test_a_failed_write_leaves_nothing_half_stored(self):
        # Before: the id record was written, the message was not, and every retry was told
        # "already have it". Now both are one transaction.
        self.table.fail_next_transaction = True
        with self.assertRaises(ClientError):
            self.store.put_once(item(), PHONE)
        self.assertEqual(self.table.items, {})
        stored, created = self.store.put_once(item(key="1800000000900_slack-Ev000001"), PHONE)
        self.assertTrue(created)
        self.assertEqual(self.store.get(stored["key"], PHONE)["text"], "Are you coming tonight?")

    def test_numbers_come_back_as_numbers(self):
        self.store.put_once(item(), PHONE)
        got = self.store.get("1800000000000_slack-Ev000001", PHONE)
        self.assertIsInstance(got["receivedAt"], int)
        self.assertNotIn("pk", got)

    def test_same_id_in_another_box_is_its_own_record(self):
        self.assertTrue(self.store.put_once(item(), PHONE)[1])
        stored, created = self.store.put_once(item(key="1800000000005_slack-Ev000001"), INBOX)
        self.assertTrue(created)
        self.assertEqual(self.store.get(stored["key"], INBOX)["text"], "Are you coming tonight?")

    def test_old_ids_records_still_count_but_only_for_their_own_box(self):
        # Written before ids were kept per box: keyed by the id alone.
        old = item()
        self.table.items[("ids", old["id"])] = {"pk": "ids", "sk": old["id"], "key": old["key"], "box": PHONE,
                                                "expiresAt": old["expiresAt"]}
        self.table.items[(PHONE, old["key"])] = {"pk": PHONE, "sk": old["key"], **old}
        again, created = self.store.put_once(item(key="1800000000005_slack-Ev000001"), PHONE)
        self.assertEqual((created, again["key"]), (False, old["key"]))
        self.assertTrue(self.store.put_once(item(key="1800000000005_slack-Ev000001"), INBOX)[1])

    def test_a_result_is_written_only_over_what_was_read(self):
        reply = {"key": "1800000000000_reply-000001", "id": "reply-000001", "messageKey": "1799999990000_x-0000001",
                 "text": "On it", "status": "pending", "attempts": 0, "createdAt": 1, "expiresAt": 1_802_592_000}
        for store in (new_store(), FileStore(None)):
            with self.subTest(store=type(store).__name__):
                store.save(reply, REPLIES)
                self.assertTrue(store.save_if_unchanged({**reply, "attempts": 1}, REPLIES, "pending", 0))
                self.assertFalse(store.save_if_unchanged({**reply, "status": "sent"}, REPLIES, "pending", 0))  # attempts moved on
                self.assertTrue(store.save_if_unchanged({**reply, "status": "sent", "attempts": 1}, REPLIES, "pending", 1))
                self.assertFalse(store.save_if_unchanged({**reply, "attempts": 2}, REPLIES, "pending", 1))  # already sent
                self.assertEqual(store.get(reply["key"], REPLIES)["status"], "sent")
                # No attempts stored counts as 0; a reply that is gone is not written back.
                uncounted = {k: v for k, v in reply.items() if k != "attempts"}
                store.save({**uncounted, "key": "1800000000001_reply-000002"}, REPLIES)
                self.assertTrue(store.save_if_unchanged({**reply, "key": "1800000000001_reply-000002", "attempts": 1},
                                                        REPLIES, "pending", 0))
                self.assertFalse(store.save_if_unchanged({**reply, "key": "1800000000002_gone-000003"}, REPLIES, "pending", 0))
                self.assertIsNone(store.get("1800000000002_gone-000003", REPLIES))


class InboxOnDynamoTests(unittest.TestCase):
    """The whole reply round trip on DynamoStore, as it runs in AWS."""

    def setUp(self):
        self.app = App(new_store(), TOKENS, clock=lambda: 1_800_000_000.0)

    def call(self, method, path, token, body=None):
        r = self.app.handle({"rawPath": path, "requestContext": {"http": {"method": method}},
                             "headers": {"Authorization": f"Bearer {token}"},
                             "body": json.dumps(body) if body is not None else ""})
        return r["statusCode"], (json.loads(r["body"]) if r["body"] else None)

    def test_reply_round_trip(self):
        status, body = self.call("POST", "/deliver", SERVICE_TOKEN, {
            "id": "slack-Ev000001", "platform": "slack", "chat": "Direct message", "sender": "Priya",
            "text": "Lunch?", "sentAt": 1_799_999_990_000, "priority": "now", "ref": {"channel": "D1"}})
        self.assertEqual(status, 201)
        key = body["message"]["key"]
        self.assertEqual(self.call("POST", "/replies", PHONE_TOKEN, {"id": "reply-000001", "messageKey": key, "text": "Yes"})[0], 201)
        [pending] = self.call("GET", "/replies/pending", SERVICE_TOKEN)[1]["replies"]
        self.assertEqual(pending["ref"], {"channel": "D1"})
        self.assertEqual(self.call("POST", f"/replies/{pending['key']}/result", SERVICE_TOKEN, {"ok": True})[0], 200)
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE_TOKEN)[1]["replies"], [])
        self.assertEqual(self.call("GET", "/replies", PHONE_TOKEN)[1]["replies"][0]["status"], "sent")

    def test_a_late_retry_report_cannot_undo_a_sent_reply(self):
        key = self.call("POST", "/deliver", SERVICE_TOKEN, {
            "id": "slack-Ev000001", "platform": "slack", "chat": "Direct message", "sender": "Priya",
            "text": "Lunch?", "sentAt": 1_799_999_990_000, "priority": "now", "ref": {"channel": "D1"}})[1]["message"]["key"]
        self.call("POST", "/replies", PHONE_TOKEN, {"id": "reply-000001", "messageKey": key, "text": "Yes"})
        rkey = self.call("GET", "/replies/pending", SERVICE_TOKEN)[1]["replies"][0]["key"]
        store = self.app.store

        def read_then_the_other_report_lands(k, box):
            found = DynamoStore.get(store, k, box)
            if box == REPLIES:
                del store.get  # only this once
                # Two checks overlapped: the other one's "sent" lands between this read and its write.
                self.call("POST", f"/replies/{rkey}/result", SERVICE_TOKEN, {"ok": True})
            return found

        store.get = read_then_the_other_report_lands
        status, body = self.call("POST", f"/replies/{rkey}/result", SERVICE_TOKEN, {"ok": False, "retry": True})
        self.assertEqual((status, body["reply"]["status"]), (200, "sent"))
        self.assertEqual(self.call("GET", "/replies", PHONE_TOKEN)[1]["replies"][0]["status"], "sent")
        self.assertEqual(self.call("GET", "/replies/pending", SERVICE_TOKEN)[1]["replies"], [])

    def test_a_dismissed_note_does_not_come_back_on_the_pc(self):
        status, body = self.call("POST", "/messages", PHONE_TOKEN, {"id": "note-0000001", "text": "Call back", "createdAt": 1})
        self.assertEqual(status, 201)
        self.assertEqual(self.call("DELETE", f"/messages/{body['message']['key']}", DESK_TOKEN)[0], 200)
        # Right after a delete, a read that is not strongly consistent can still return the note.
        self.assertEqual(self.call("GET", "/messages", DESK_TOKEN)[1]["messages"], [])


if __name__ == "__main__":
    unittest.main()

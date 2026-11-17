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
from store import PHONE, DynamoStore  # noqa: E402

PHONE_TOKEN = "phone-token-dynamo-0001"
SERVICE_TOKEN = "service-token-dynamo-0002"
TOKENS = {
    hashlib.sha256(PHONE_TOKEN.encode()).hexdigest(): {"device": "phone", "scopes": ["send", "inbox", "reply"]},
    hashlib.sha256(SERVICE_TOKEN.encode()).hexdigest(): {"device": "messages", "scopes": ["deliver", "outbox"]},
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


if __name__ == "__main__":
    unittest.main()

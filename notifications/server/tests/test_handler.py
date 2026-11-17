"""Tests for the inbox API. Run from the backend folder:  python -m unittest -v"""

import hashlib
import json
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from handler import App  # noqa: E402
from store import FileStore  # noqa: E402

PHONE = "phone-token-for-tests-0001"
DESK = "desk-token-for-tests-0002"
TOKENS = {
    hashlib.sha256(PHONE.encode()).hexdigest(): {"device": "phone", "scopes": ["send"]},
    hashlib.sha256(DESK.encode()).hexdigest(): {"device": "desktop", "scopes": ["read", "manage"]},
}


class Clock:
    def __init__(self, t=1_800_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


def event(method, path, token=None, body=None, query=None):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    return {
        "rawPath": path,
        "requestContext": {"http": {"method": method}},
        "headers": headers,
        "queryStringParameters": query,
        # Plain UTF-8, as the phone and the messages service send it.
        "body": json.dumps(body, ensure_ascii=False) if isinstance(body, (dict, list)) else body,
    }


class InboxTests(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.app = App(FileStore(None), TOKENS, ttl_days=30, clock=self.clock)

    def send(self, msg_id="msg-00000001", text="Call the dentist back", token=PHONE, created=1_799_999_000_000):
        return self.app.handle(event("POST", "/messages", token, {"id": msg_id, "text": text, "createdAt": created}))

    def body(self, response):
        return json.loads(response["body"]) if response["body"] else None

    # ---------------------------------------------------------------- auth

    def test_health_needs_no_token(self):
        r = self.app.handle(event("GET", "/health"))
        self.assertEqual(r["statusCode"], 200)

    def test_missing_and_wrong_tokens_are_refused(self):
        self.assertEqual(self.app.handle(event("GET", "/messages"))["statusCode"], 401)
        self.assertEqual(self.app.handle(event("GET", "/messages", "not-a-real-token"))["statusCode"], 401)

    def test_each_token_only_does_its_job(self):
        self.assertEqual(self.app.handle(event("GET", "/messages", PHONE))["statusCode"], 403)
        self.assertEqual(self.send(token=DESK)["statusCode"], 403)
        self.assertEqual(self.app.handle(event("DELETE", "/messages/1800000000000_msg-00000001", PHONE))["statusCode"], 403)

    # ---------------------------------------------------------------- send

    def test_send_then_read(self):
        r = self.send()
        self.assertEqual(r["statusCode"], 201)
        msg = self.body(r)["message"]
        self.assertEqual(msg["text"], "Call the dentist back")
        self.assertEqual(msg["device"], "phone")
        self.assertTrue(msg["key"].startswith("1800000000000_"))
        listed = self.body(self.app.handle(event("GET", "/messages", DESK)))
        self.assertEqual([m["id"] for m in listed["messages"]], ["msg-00000001"])
        self.assertEqual(listed["cursor"], msg["key"])

    def test_resend_with_same_id_is_stored_once(self):
        first = self.body(self.send())["message"]
        self.clock.t += 5
        again = self.send()
        self.assertEqual(again["statusCode"], 200)
        self.assertEqual(self.body(again)["message"]["key"], first["key"])
        listed = self.body(self.app.handle(event("GET", "/messages", DESK)))
        self.assertEqual(len(listed["messages"]), 1)

    def test_validation(self):
        self.assertEqual(self.send(text="   ")["statusCode"], 400)
        self.assertEqual(self.send(text="x" * 2001)["statusCode"], 400)
        self.assertEqual(self.send(msg_id="bad id!")["statusCode"], 400)
        self.assertEqual(self.send(created="yesterday")["statusCode"], 400)
        r = self.app.handle(event("POST", "/messages", PHONE, "not json"))
        self.assertEqual(r["statusCode"], 400)
        r = self.app.handle(event("POST", "/messages", PHONE, "x" * 17000))
        self.assertEqual(r["statusCode"], 413)

    def test_text_at_the_limit_is_accepted(self):
        self.assertEqual(self.send(text="x" * 2000)["statusCode"], 201)
        # 2,000 emoji are 8,000 bytes of UTF-8: still one note, not "too large".
        self.assertEqual(self.send(text="🙂" * 2000, msg_id="emoji-0000001")["statusCode"], 201)

    # ---------------------------------------------------------------- read

    def test_cursor_returns_only_newer_messages_in_order(self):
        self.send("msg-aaaaaaaa", "first")
        self.clock.t += 1
        self.send("msg-bbbbbbbb", "second")
        page = self.body(self.app.handle(event("GET", "/messages", DESK)))
        self.assertEqual([m["text"] for m in page["messages"]], ["first", "second"])
        self.clock.t += 1
        self.send("msg-cccccccc", "third")
        newer = self.body(self.app.handle(event("GET", "/messages", DESK, query={"after": page["cursor"]})))
        self.assertEqual([m["text"] for m in newer["messages"]], ["third"])

    def test_message_queued_offline_still_shows_up_after_the_cursor(self):
        self.send("msg-aaaaaaaa", "sent live")
        cursor = self.body(self.app.handle(event("GET", "/messages", DESK)))["cursor"]
        self.clock.t += 60
        # Written hours ago on the phone, delivered now.
        self.send("msg-bbbbbbbb", "queued offline", created=1_799_000_000_000)
        newer = self.body(self.app.handle(event("GET", "/messages", DESK, query={"after": cursor})))
        self.assertEqual([m["text"] for m in newer["messages"]], ["queued offline"])

    def test_paging_with_limit(self):
        for n in range(5):
            self.clock.t += 1
            self.send(f"msg-0000000{n}", f"note {n}")
        page = self.body(self.app.handle(event("GET", "/messages", DESK, query={"limit": "2"})))
        self.assertEqual(len(page["messages"]), 2)
        self.assertTrue(page["more"])

    def test_expired_messages_are_not_returned(self):
        self.send()
        self.clock.t += 31 * 86400
        listed = self.body(self.app.handle(event("GET", "/messages", DESK)))
        self.assertEqual(listed["messages"], [])

    def test_bad_cursor_and_limit(self):
        self.assertEqual(self.app.handle(event("GET", "/messages", DESK, query={"after": "../etc"}))["statusCode"], 400)
        self.assertEqual(self.app.handle(event("GET", "/messages", DESK, query={"limit": "lots"}))["statusCode"], 400)

    # ---------------------------------------------------------------- dismiss

    def test_dismiss(self):
        key = self.body(self.send())["message"]["key"]
        r = self.app.handle(event("DELETE", f"/messages/{key}", DESK))
        self.assertEqual(r["statusCode"], 200)
        listed = self.body(self.app.handle(event("GET", "/messages", DESK)))
        self.assertEqual(listed["messages"], [])
        # A late retry of a dismissed message does not bring it back.
        self.assertEqual(self.send()["statusCode"], 200)
        self.assertEqual(self.body(self.app.handle(event("GET", "/messages", DESK)))["messages"], [])

    def test_dismiss_rejects_bad_keys(self):
        self.assertEqual(self.app.handle(event("DELETE", "/messages/../../x", DESK))["statusCode"], 400)

    # ---------------------------------------------------------------- misc

    def test_unknown_routes(self):
        self.assertEqual(self.app.handle(event("GET", "/admin", DESK))["statusCode"], 404)
        self.assertEqual(self.app.handle(event("PUT", "/messages", DESK))["statusCode"], 405)

    def test_server_errors_do_not_leak_details(self):
        class Broken(FileStore):
            def list_after(self, after, limit, box="inbox"):
                raise RuntimeError("database password is hunter2")

        app = App(Broken(None), TOKENS, clock=self.clock)
        r = app.handle(event("GET", "/messages", DESK))
        self.assertEqual(r["statusCode"], 500)
        self.assertNotIn("hunter2", r["body"])

    def test_file_store_survives_a_restart(self):
        import tempfile

        path = os.path.join(tempfile.mkdtemp(), "inbox.json")
        app = App(FileStore(path), TOKENS, clock=self.clock)
        app.handle(event("POST", "/messages", PHONE, {"id": "msg-00000009", "text": "kept", "createdAt": 1}))
        reopened = App(FileStore(path), TOKENS, clock=self.clock)
        listed = json.loads(reopened.handle(event("GET", "/messages", DESK))["body"])
        self.assertEqual([m["text"] for m in listed["messages"]], ["kept"])


if __name__ == "__main__":
    unittest.main()

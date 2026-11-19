"""Tests for the notes API. Run from the server folder:  python -m unittest discover -s tests -v"""

import hashlib
import http.client
import json
import os
import socket
import sys
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))  # local_server.py
sys.path.insert(0, os.path.join(HERE, "..", "src"))
sys.path.insert(0, HERE)

import fake_dynamo  # noqa: E402  (installs boto3/botocore stand-ins when boto3 is not installed)
import fake_s3  # noqa: E402
from blobs import LocalBlobs, S3Blobs  # noqa: E402
from handler import App, audio_key  # noqa: E402
from store import DynamoStore, FileStore  # noqa: E402

PHONE = "phone-token-notes-0001"
DESK = "desk-token-notes-0002"
TOKENS = {
    hashlib.sha256(PHONE.encode()).hexdigest(): {"device": "phone", "scopes": ["write", "read"]},
    hashlib.sha256(DESK.encode()).hexdigest(): {"device": "desktop", "scopes": ["read"]},
}


class Clock:
    def __init__(self, t=1_800_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


def text_note(text="Buy milk\nand bread", version=1, **extra):
    return {"kind": "text", "text": text, "createdAt": 1_799_999_000_000, "updatedAt": 1_799_999_000_000,
            "version": version, **extra}


class Base(unittest.TestCase):
    store_factory = staticmethod(lambda: FileStore(None))

    def setUp(self):
        self.clock = Clock()
        self.blobs = LocalBlobs(None, "blob-secret", clock=self.clock)
        self.app = App(self.store_factory(), self.blobs, TOKENS, clock=self.clock)

    def call(self, method, path, token=None, body=None, query=None):
        r = self.app.handle({
            "rawPath": path,
            "requestContext": {"http": {"method": method}},
            "headers": {"Authorization": f"Bearer {token}", "Host": "127.0.0.1:8790"} if token else {},
            "queryStringParameters": query,
            "body": json.dumps(body, ensure_ascii=False) if body is not None else "",
        })
        return r["statusCode"], (json.loads(r["body"]) if r["body"] else None)

    def put(self, note_id, note, token=PHONE):
        return self.call("PUT", f"/notes/{note_id}", token, note)

    def feed(self, token=DESK, after=""):
        return self.call("GET", "/notes", token, query={"after": after} if after else None)[1]

    def record(self, note_id, data=b"\x00\x00\x00\x18ftypM4A fake audio"):
        status, link = self.call("POST", f"/notes/{note_id}/audio", PHONE, {"type": "audio/mp4", "size": len(data)})
        self.assertEqual(status, 200)
        # What the phone does with the link: upload the file straight to storage.
        self.assertIn("/blob/audio/", link["uploadUrl"])
        self.blobs.write(link["key"], data)
        return link


class NotesTests(Base):
    def test_health_needs_no_token_and_others_do(self):
        self.assertEqual(self.call("GET", "/health")[0], 200)
        self.assertEqual(self.call("GET", "/notes")[0], 401)
        self.assertEqual(self.call("GET", "/notes", "wrong-token")[0], 401)

    def test_desktop_reads_but_cannot_write(self):
        self.assertEqual(self.put("note-0000001", text_note(), token=DESK)[0], 403)
        self.assertEqual(self.call("POST", "/notes/note-0000001/audio", DESK, {"size": 10})[0], 403)
        self.assertEqual(self.call("GET", "/notes", DESK)[0], 200)

    def test_write_then_read(self):
        status, body = self.put("note-0000001", text_note())
        self.assertEqual(status, 201)
        [n] = self.feed()["notes"]
        self.assertEqual((n["id"], n["kind"], n["text"], n["version"], n["deleted"]),
                         ("note-0000001", "text", "Buy milk\nand bread", 1, False))

    def test_newer_version_wins_and_repeats_change_nothing(self):
        self.put("note-0000001", text_note("first"))
        self.assertEqual(self.put("note-0000001", text_note("first"))[0], 200)  # the phone retrying
        self.clock.t += 5
        self.assertEqual(self.put("note-0000001", text_note("second", version=2))[1]["note"]["text"], "second")
        # Version 1 arriving late (an old retry) does not undo the edit.
        self.assertEqual(self.put("note-0000001", text_note("first", version=1))[1]["note"]["text"], "second")
        [n] = self.feed()["notes"]
        self.assertEqual((n["text"], n["version"]), ("second", 2))

    def test_feed_lists_changes_in_order_with_a_cursor(self):
        for i in range(5):
            self.clock.t += 1
            self.put(f"note-000000{i}", text_note(f"note {i}"))
        first = self.call("GET", "/notes", DESK, query={"limit": "2"})[1]
        self.assertEqual(([n["text"] for n in first["notes"]], first["more"]), (["note 0", "note 1"], True))
        rest = self.feed(after=first["cursor"])
        self.assertEqual([n["text"] for n in rest["notes"]], ["note 2", "note 3", "note 4"])
        # An edit moves the note to the end of the feed, so the PC sees it after its cursor.
        self.clock.t += 1
        self.put("note-0000000", text_note("note 0, edited", version=2))
        again = self.feed(after=rest["cursor"])
        self.assertEqual([n["text"] for n in again["notes"]], ["note 0, edited"])
        # A bare time works too: the PC re-reads the last two minutes that way.
        recent = self.feed(after=f"{int(self.clock.t * 1000) - 1500:013d}")
        self.assertEqual([n["text"] for n in recent["notes"]], ["note 4", "note 0, edited"])

    def test_bad_input(self):
        cases = [
            ("bad id!", text_note()),
            ("note-0000001", text_note(kind="video")),
            ("note-0000001", text_note(text="")),
            ("note-0000001", text_note(text="x" * 20001)),
            ("note-0000001", text_note(version=0)),
            ("note-0000001", text_note(version="2")),
            ("note-0000001", text_note(createdAt="yesterday")),
            ("note-0000001", text_note(deleted="yes")),
            ("note-0000001", text_note(audio={"durationMs": 1000})),
        ]
        for note_id, body in cases:
            status, _ = self.put(note_id, body)
            self.assertIn(status, (400, 404), (note_id, body))
        self.assertEqual(self.call("GET", "/notes", DESK, query={"after": "nonsense"})[0], 400)

    def test_long_text_in_any_language(self):
        self.assertEqual(self.put("note-0000001", text_note("🙂" * 20000))[0], 201)

    def test_text_cannot_turn_into_voice(self):
        self.put("note-0000001", text_note())
        self.record("note-0000001")
        status, _ = self.put("note-0000001", {**text_note(version=2), "kind": "voice", "audio": {"durationMs": 1000}})
        self.assertEqual(status, 400)


class VoiceTests(Base):
    def voice(self, version=1, caption="", **extra):
        return {"kind": "voice", "text": caption, "createdAt": 1_799_999_000_000, "updatedAt": 1_799_999_000_000,
                "version": version, "audio": {"durationMs": 4200}, **extra}

    def test_upload_then_note_then_play(self):
        link = self.record("note-voice01")
        self.assertEqual(link["key"], audio_key("note-voice01"))
        status, body = self.put("note-voice01", self.voice(caption="Idea for the garden"))
        self.assertEqual(status, 201)
        self.assertEqual(body["note"]["audio"], {"durationMs": 4200, "size": len(b"\x00\x00\x00\x18ftypM4A fake audio")})
        [n] = self.feed()["notes"]
        self.assertNotIn("key", n["audio"])  # storage details stay on the server
        status, play = self.call("GET", "/notes/note-voice01/audio", DESK)
        self.assertEqual(status, 200)
        self.assertIn("/blob/audio/note-voice01.m4a?expires=", play["url"])

    def test_note_before_its_recording_is_turned_away_until_it_arrives(self):
        self.assertEqual(self.put("note-voice01", self.voice())[0], 409)
        self.record("note-voice01")
        self.assertEqual(self.put("note-voice01", self.voice())[0], 201)

    def test_links_are_signed_and_expire(self):
        data = b"\x00\x00\x00\x18ftypM4A fake audio"
        link = self.record("note-voice01", data)
        size = len(data)
        self.assertEqual(link["headers"], {"Content-Type": "audio/mp4", "Content-Length": str(size)})
        q = dict(p.split("=", 1) for p in link["uploadUrl"].split("?", 1)[1].split("&"))
        self.assertTrue(self.blobs.allows("PUT", "audio/note-voice01.m4a", q["expires"], q["sig"], size))
        self.assertFalse(self.blobs.allows("PUT", "audio/note-voice01.m4a", q["expires"], q["sig"], size + 1))  # this size only
        self.assertFalse(self.blobs.allows("PUT", "audio/note-voice01.m4a", q["expires"], q["sig"]))
        self.assertFalse(self.blobs.allows("GET", "audio/note-voice01.m4a", q["expires"], q["sig"]))  # upload link only
        self.assertFalse(self.blobs.allows("PUT", "audio/note-voice02.m4a", q["expires"], q["sig"], size))  # this file only
        self.clock.t += 901
        self.assertFalse(self.blobs.allows("PUT", "audio/note-voice01.m4a", q["expires"], q["sig"], size))

    def test_upload_limits(self):
        self.assertEqual(self.call("POST", "/notes/note-voice01/audio", PHONE, {"type": "audio/mp4", "size": 26 * 1024 * 1024})[0], 400)
        self.assertEqual(self.call("POST", "/notes/note-voice01/audio", PHONE, {"type": "video/mp4", "size": 100})[0], 400)

    def test_caption_edit_keeps_the_recording(self):
        self.record("note-voice01")
        self.put("note-voice01", self.voice())
        self.assertEqual(self.put("note-voice01", self.voice(version=2, caption="Garden"))[1]["note"]["text"], "Garden")
        self.assertEqual(self.call("GET", "/notes/note-voice01/audio", DESK)[0], 200)


class DeleteTests(Base):
    def test_deleted_note_stays_in_the_feed_as_a_tombstone_then_goes(self):
        self.put("note-0000001", text_note("secret plan"))
        self.clock.t += 5
        status, body = self.put("note-0000001", text_note("secret plan", version=2, deleted=True))
        self.assertEqual(status, 200)
        [n] = self.feed()["notes"]
        self.assertEqual((n["deleted"], n["text"]), (True, ""))  # the text is gone from the server
        self.clock.t += 91 * 86400
        self.assertEqual(self.feed()["notes"], [])

    def test_deleting_a_voice_note_deletes_its_recording(self):
        self.record("note-voice01")
        self.put("note-voice01", VoiceTests.voice(self))
        self.put("note-voice01", {**VoiceTests.voice(self, version=2), "deleted": True})
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))
        self.assertEqual(self.call("GET", "/notes/note-voice01/audio", DESK)[0], 404)
        # A late upload request for a deleted note is refused.
        self.assertEqual(self.call("POST", "/notes/note-voice01/audio", PHONE, {"type": "audio/mp4", "size": 10})[0], 409)

    def test_a_late_old_version_cannot_bring_a_deleted_note_back(self):
        self.put("note-0000001", text_note())
        self.put("note-0000001", text_note(version=2, deleted=True))
        self.put("note-0000001", text_note(version=1))
        self.assertTrue(self.feed()["notes"][0]["deleted"])

    def test_a_recording_that_lands_after_the_delete_goes_when_the_tombstone_comes_again(self):
        link = self.record("note-voice01")
        self.put("note-voice01", VoiceTests.voice(self))
        tombstone = {**VoiceTests.voice(self, version=2), "deleted": True}
        self.put("note-voice01", tombstone)
        # An upload started before the delete finishes after it: its link was still valid.
        self.blobs.write(link["key"], b"late audio")
        self.assertEqual(self.put("note-voice01", tombstone)[0], 200)  # a repeat, but the recording goes
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))

    def test_a_late_old_version_of_a_deleted_voice_note_clears_a_stray_recording(self):
        link = self.record("note-voice01")
        self.put("note-voice01", VoiceTests.voice(self))
        self.put("note-voice01", {**VoiceTests.voice(self, version=2), "deleted": True})
        self.blobs.write(link["key"], b"late audio")
        self.assertEqual(self.put("note-voice01", VoiceTests.voice(self, version=1))[0], 200)
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))
        self.assertTrue(self.feed()["notes"][0]["deleted"])


def dynamo_store():
    store = DynamoStore.__new__(DynamoStore)  # skip boto3.resource(); the table is the stand-in
    store.table = fake_dynamo.FakeTable()
    return store


# Every test again, on the AWS storage code (with an in-memory table).
class OnDynamoTests(NotesTests):
    store_factory = staticmethod(dynamo_store)


class VoiceOnDynamoTests(VoiceTests):
    store_factory = staticmethod(dynamo_store)


class DeleteOnDynamoTests(DeleteTests):
    store_factory = staticmethod(dynamo_store)

    def test_a_delete_whose_reply_was_lost_still_deletes_the_recording(self):
        self.record("note-voice01")
        self.put("note-voice01", VoiceTests.voice(self))
        # The tombstone lands, its reply is lost, and botocore's retry fails the version check:
        # the store says "not written" for a delete that happened.
        self.app.store.table.lose_next_reply = True
        status, body = self.put("note-voice01", {**VoiceTests.voice(self, version=2), "deleted": True})
        self.assertEqual((status, body["note"]["deleted"]), (200, True))
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))


def s3_blobs():
    blobs = S3Blobs.__new__(S3Blobs)  # skip boto3.client(); the client is the stand-in
    blobs.bucket = "test-audio"
    blobs.s3 = fake_s3.FakeS3()
    return blobs


class S3Tests(Base):
    """The S3 storage code, against an in-memory stand-in for S3."""

    store_factory = staticmethod(dynamo_store)

    def setUp(self):
        super().setUp()
        self.blobs = self.app.blobs = s3_blobs()
        self.s3 = self.blobs.s3

    def link(self, note_id, size):
        status, link = self.call("POST", f"/notes/{note_id}/audio", PHONE, {"type": "audio/mp4", "size": size})
        self.assertEqual(status, 200)
        return link

    def test_upload_link_is_signed_for_the_declared_size_only(self):
        link = self.link("note-voice01", 10)
        self.assertEqual(self.s3.signed[link["uploadUrl"]]["ContentLength"], 10)
        self.assertEqual(self.s3.upload(link["uploadUrl"], b"x" * 11, "audio/mp4"), 403)
        self.assertEqual(self.s3.upload(link["uploadUrl"], b"x" * 9, "audio/mp4"), 403)
        self.assertEqual(self.put("note-voice01", VoiceTests.voice(self))[0], 409)  # nothing arrived
        self.assertEqual(self.s3.upload(link["uploadUrl"], b"x" * 10, "audio/mp4"), 200)
        status, body = self.put("note-voice01", VoiceTests.voice(self))
        self.assertEqual((status, body["note"]["audio"]["size"]), (201, 10))

    def test_a_recording_uploaded_after_its_note_was_deleted_is_removed(self):
        link = self.link("note-voice01", 10)
        tombstone = {**VoiceTests.voice(self, version=2), "deleted": True}
        self.assertEqual(self.put("note-voice01", tombstone)[0], 201)  # deleted while uploading
        self.assertEqual(self.s3.upload(link["uploadUrl"], b"x" * 10, "audio/mp4"), 200)  # the link still works
        self.assertEqual(self.put("note-voice01", tombstone)[0], 200)  # so the phone sends its tombstone again
        self.assertEqual(self.s3.objects, {})


class LocalServerTests(unittest.TestCase):
    """local_server.py's recording links, over real HTTP on this PC."""

    def setUp(self):
        import local_server

        self.blobs = LocalBlobs(None, "blob-secret")
        self.server = local_server.make_server("127.0.0.1", 0, App(FileStore(None), self.blobs, TOKENS), self.blobs)
        self.server.RequestHandlerClass.log_message = lambda *a: None  # keep the test output quiet
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.port = self.server.server_address[1]

    def upload_path(self, size):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            conn.request("POST", "/notes/note-voice01/audio", json.dumps({"type": "audio/mp4", "size": size}),
                         {"Authorization": f"Bearer {PHONE}", "Content-Type": "application/json"})
            reply = conn.getresponse()
            self.assertEqual(reply.status, 200)
            url = json.loads(reply.read())["uploadUrl"]
        finally:
            conn.close()
        return url[url.index("/blob/"):]

    def put(self, path, data, length=None):
        """A PUT sent in one piece, so the server has all of it before it answers. Returns the status."""
        head = (f"PUT {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: audio/mp4\r\n"
                f"Content-Length: {len(data) if length is None else length}\r\n\r\n")
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as s:
            s.sendall(head.encode() + data)
            s.shutdown(socket.SHUT_WR)
            with s.makefile("rb") as reply:
                return int(reply.readline().split()[1])

    def test_upload_must_be_exactly_the_declared_length(self):
        path = self.upload_path(10)
        self.assertEqual(self.put(path, b"x" * 11), 403)
        self.assertEqual(self.put(path, b"x" * 9), 403)
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))
        self.assertEqual(self.put(path, b"x" * 10), 200)
        self.assertEqual(self.blobs.size(audio_key("note-voice01")), 10)

    def test_an_upload_that_stops_part_way_is_not_kept(self):
        path = self.upload_path(10)
        self.assertEqual(self.put(path, b"x" * 5, length=10), 400)
        self.assertIsNone(self.blobs.size(audio_key("note-voice01")))


if __name__ == "__main__":
    unittest.main()

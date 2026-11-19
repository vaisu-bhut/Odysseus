"""Runs the notes API on this PC, for testing without AWS.

    python local_server.py              listens on http://0.0.0.0:8790
    python local_server.py --port 9001

Notes are kept in .local/notes.json and recordings in .local/audio/. On first start it creates a
phone token and a desktop token in .local/dev-tokens.json. The Android emulator reaches this PC at
http://10.0.2.2:8790; Calm Inbox uses http://127.0.0.1:8790. Upload and playback links point at
/blob/... on this same server, signed and short-lived like the S3 links in AWS.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "src"))

from blobs import LocalBlobs  # noqa: E402
from handler import App  # noqa: E402
from store import FileStore  # noqa: E402

LOCAL = os.path.join(HERE, ".local")
CORS_ORIGINS = {"http://tauri.localhost", "tauri://localhost", "http://localhost:1420"}
MAX_UPLOAD = 25 * 1024 * 1024

# Same scopes as tools/new_tokens.py uses in AWS.
SCOPES = {
    "phone": ["write", "read"],
    "desktop": ["read"],
}


def dev_tokens() -> dict:
    os.makedirs(LOCAL, exist_ok=True)
    path = os.path.join(LOCAL, "dev-tokens.json")
    tokens = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            tokens = json.load(f)
    missing = [name for name in [*SCOPES, "blob-secret"] if name not in tokens]
    if missing:
        for name in missing:
            tokens[name] = secrets.token_urlsafe(32)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(tokens, f, indent=1)
    return tokens


def _content_length(headers) -> int:
    try:
        return int(headers.get("content-length") or 0)
    except ValueError:
        return -1


def make_server(host: str, port: int, app: App, blobs: LocalBlobs) -> ThreadingHTTPServer:
    """The API and the recording links on one address. The tests use it too."""

    class Handler(BaseHTTPRequestHandler):
        def _cors(self):
            origin = self.headers.get("origin")
            if origin in CORS_ORIGINS:
                # AWS adds these from the function URL and bucket settings; locally we add them here.
                self.send_header("access-control-allow-origin", origin)
                self.send_header("access-control-allow-headers", "authorization, content-type")
                self.send_header("access-control-allow-methods", "GET, PUT, POST")
                self.send_header("access-control-max-age", "3600")

        def _send(self, status: int, body: bytes, content_type: str = "application/json"):
            self.send_response(status)
            self.send_header("content-type", content_type)
            self.send_header("content-length", str(len(body)))
            self._cors()
            self.end_headers()
            self.wfile.write(body)

        def _blob(self, parts):
            key = unquote(parts.path[len("/blob/"):])
            query = {k: v[-1] for k, v in parse_qs(parts.query).items()}
            if self.command == "OPTIONS":
                return self._send(204, b"")
            # An upload link is signed for one exact length, as in S3: any other length is refused.
            length = _content_length(self.headers) if self.command == "PUT" else None
            if not blobs.allows(self.command, key, query.get("expires", ""), query.get("sig", ""), length):
                return self._send(403, b'{"error": "Link expired or not valid."}')
            if self.command == "PUT":
                if length <= 0 or length > MAX_UPLOAD:
                    return self._send(400, b'{"error": "Empty or too large."}')
                data = self.rfile.read(length)
                if len(data) != length:
                    # The phone lost its connection part-way: keep nothing, so it uploads again.
                    return self._send(400, b'{"error": "The upload stopped part-way."}')
                blobs.write(key, data)
                return self._send(200, b"")
            data = blobs.read(key)
            if data is None:
                return self._send(404, b'{"error": "Not found."}')
            return self._send(200, data, "audio/mp4")

        def _run(self):
            parts = urlsplit(self.path)
            if parts.path.startswith("/blob/"):
                return self._blob(parts)
            length = int(self.headers.get("content-length") or 0)
            raw = self.rfile.read(length).decode("utf-8", "replace") if length else ""
            query = {k: v[-1] for k, v in parse_qs(parts.query).items()} or None
            result = app.handle({
                "rawPath": parts.path,
                "requestContext": {"http": {"method": self.command}},
                "headers": dict(self.headers.items()),
                "queryStringParameters": query,
                "body": raw,
            })
            self._send(result["statusCode"], result["body"].encode("utf-8"))

        do_GET = do_POST = do_PUT = do_OPTIONS = _run

        def log_message(self, fmt, *a):
            sys.stdout.write("%s  %s\n" % (self.log_date_time_string(), fmt % a))
            sys.stdout.flush()

    return ThreadingHTTPServer((host, port), Handler)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8790)
    args = parser.parse_args()

    plain = dev_tokens()
    tokens = {
        hashlib.sha256(plain[name].encode()).hexdigest(): {"device": name, "scopes": scopes}
        for name, scopes in SCOPES.items()
    }
    blobs = LocalBlobs(os.path.join(LOCAL, "audio-store"), plain["blob-secret"])
    app = App(FileStore(os.path.join(LOCAL, "notes.json")), blobs, tokens)
    server = make_server(args.host, args.port, app, blobs)
    print(f"Notes API on http://{args.host}:{args.port}  (emulator: http://10.0.2.2:{args.port}, PC: http://127.0.0.1:{args.port})")
    print(f"Tokens are in {os.path.join(LOCAL, 'dev-tokens.json')}")
    sys.stdout.flush()
    server.serve_forever()


if __name__ == "__main__":
    main()

"""Runs the inbox API on this PC, for testing without AWS.

    python local_server.py              listens on http://0.0.0.0:8787
    python local_server.py --port 9000

Messages are kept in .local/inbox.json. On first start it creates a phone token and a desktop
token in .local/dev-tokens.json and prints them. The Android emulator reaches this PC at
http://10.0.2.2:8787.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "src"))

from handler import App  # noqa: E402
from store import FileStore  # noqa: E402

LOCAL = os.path.join(HERE, ".local")
CORS_ORIGINS = {"http://tauri.localhost", "tauri://localhost", "http://localhost:1420"}


def dev_tokens() -> dict:
    os.makedirs(LOCAL, exist_ok=True)
    path = os.path.join(LOCAL, "dev-tokens.json")
    tokens = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            tokens = json.load(f)
    missing = [name for name in SCOPES if name not in tokens]
    if missing:
        for name in missing:
            tokens[name] = secrets.token_urlsafe(32)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(tokens, f, indent=1)
    return tokens


# Same scopes as tools/new_tokens.py uses for the real inbox.
SCOPES = {
    "phone": ["send", "inbox", "reply"],
    "desktop": ["read", "manage"],
    "messages": ["deliver", "outbox"],
}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    args = parser.parse_args()

    plain = dev_tokens()
    tokens = {
        hashlib.sha256(plain[name].encode()).hexdigest(): {"device": name, "scopes": scopes}
        for name, scopes in SCOPES.items()
    }
    app = App(FileStore(os.path.join(LOCAL, "inbox.json")), tokens)

    class Handler(BaseHTTPRequestHandler):
        def _run(self):
            parts = urlsplit(self.path)
            length = int(self.headers.get("content-length") or 0)
            raw = self.rfile.read(length).decode("utf-8", "replace") if length else ""
            query = {k: v[-1] for k, v in parse_qs(parts.query).items()} or None
            event = {
                "rawPath": parts.path,
                "requestContext": {"http": {"method": self.command}},
                "headers": dict(self.headers.items()),
                "queryStringParameters": query,
                "body": raw,
            }
            result = app.handle(event)
            self.send_response(result["statusCode"])
            for k, v in result["headers"].items():
                self.send_header(k, v)
            origin = self.headers.get("origin")
            if origin in CORS_ORIGINS:
                # AWS adds these itself from the function URL settings; locally we add them here.
                self.send_header("access-control-allow-origin", origin)
                self.send_header("access-control-allow-headers", "authorization, content-type")
                self.send_header("access-control-allow-methods", "GET, POST, DELETE")
                self.send_header("access-control-max-age", "3600")
            body = result["body"].encode("utf-8")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_GET = do_POST = do_DELETE = do_OPTIONS = do_PUT = _run

        def log_message(self, fmt, *a):
            sys.stdout.write("%s  %s\n" % (self.log_date_time_string(), fmt % a))
            sys.stdout.flush()

    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"Inbox API on http://{args.host}:{args.port}  (emulator: http://10.0.2.2:{args.port})")
    print(f"Tokens are in {os.path.join(LOCAL, 'dev-tokens.json')}")
    sys.stdout.flush()
    server.serve_forever()


if __name__ == "__main__":
    main()

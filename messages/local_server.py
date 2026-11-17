"""Runs the messages service on this PC, for testing without AWS.

    python local_server.py --fake         stand-in Slack and Gmail (see tools/simulate.py)
    python local_server.py --fake --gmail-accounts main,work    two stand-in Gmail accounts
    python local_server.py                real Slack and Gmail, with secrets in .local/config.json

It listens on http://127.0.0.1:8788 (Slack events at /slack/events) and checks Gmail and waiting
replies every 20 seconds. It talks to the local inbox (notifications/server/local_server.py) and
uses that inbox's "messages" test token unless .local/config.json says otherwise.

.local/config.json (only needed without --fake; tools/gmail_login.py --save-local fills in Gmail):
    {"inboxUrl": "http://127.0.0.1:8787", "inboxToken": "...",
     "slack": {"signingSecret": "...", "userToken": "xoxp-..."},
     "gmail": {"clientId": "...", "clientSecret": "...", "refreshToken": "...",
               "accounts": {"work": "<refresh token of a second account>"}}}
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "src"))

from handler import make_service  # noqa: E402
from inbox import InboxClient  # noqa: E402
from rules import load_rules  # noqa: E402
from service import Service  # noqa: E402
from state import FileState  # noqa: E402

LOCAL = os.path.join(HERE, ".local")
INBOX_TOKENS = os.path.join(HERE, "..", "notifications", "server", ".local", "dev-tokens.json")
FAKE_SLACK_SECRET = "local-fake-signing-secret"


def load_config() -> dict:
    path = os.path.join(LOCAL, "config.json")
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    return {}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--fake", action="store_true", help="stand-in Slack and Gmail")
    parser.add_argument("--port", type=int, default=8788)
    parser.add_argument("--every", type=int, default=20, help="seconds between Gmail/reply checks")
    parser.add_argument("--gmail-accounts", default="main",
                        help="with --fake: stand-in Gmail accounts, comma separated (default: main)")
    args = parser.parse_args()

    os.makedirs(LOCAL, exist_ok=True)
    config = load_config()
    inbox_url = config.get("inboxUrl", "http://127.0.0.1:8787")
    inbox_token = config.get("inboxToken")
    if not inbox_token and os.path.exists(INBOX_TOKENS):
        with open(INBOX_TOKENS, encoding="utf-8") as f:
            inbox_token = json.load(f).get("messages")
    if not inbox_token:
        sys.exit("No inbox token. Start notifications/server/local_server.py once, or set inboxToken in .local/config.json.")

    inbox = InboxClient(inbox_url, inbox_token)
    state = FileState(os.path.join(LOCAL, "state-fake.json" if args.fake else "state.json"))
    if args.fake:
        from fakes import FakeGmailApi, FakeSlackApi, fake_gmail_address, fake_gmail_path

        labels = [label.strip() for label in args.gmail_accounts.split(",") if label.strip()]
        service = Service(inbox, state, load_rules(),
                          slack_api=FakeSlackApi(names_path=os.path.join(LOCAL, "fake-slack-names.json"),
                                                 sent_path=os.path.join(LOCAL, "fake-slack-sent.json")),
                          slack_secret=FAKE_SLACK_SECRET,
                          gmail_accounts={label: FakeGmailApi(fake_gmail_path(LOCAL, label), fake_gmail_address(label))
                                          for label in labels})
    else:
        slack = config.get("slack", {})
        g = config.get("gmail", {})
        secrets = {
            "slack-signing-secret": slack.get("signingSecret", ""),
            "slack-user-token": slack.get("userToken", ""),
            "gmail-client-id": g.get("clientId", ""),
            "gmail-client-secret": g.get("clientSecret", ""),
            "gmail-refresh-token": g.get("refreshToken", ""),
        }
        for label, token in (g.get("accounts") or {}).items():
            secrets["gmail-refresh-token-" + label] = token
        service = make_service(inbox, state, load_rules(), secrets)
    print("Gmail accounts:", ", ".join(service.gmail) or "none")

    def busy(part) -> bool:
        """Anything worth printing: a count above zero, a first start, an error."""
        if isinstance(part, dict):
            return any(busy(v) for v in part.values())
        return bool(part)

    def ticker():
        while True:
            result = service.tick()
            if busy(result):
                print(time.strftime("%H:%M:%S"), "tick", json.dumps(result))
                sys.stdout.flush()
            time.sleep(args.every)

    threading.Thread(target=ticker, daemon=True).start()

    class Handler(BaseHTTPRequestHandler):
        def _run(self):
            length = int(self.headers.get("content-length") or 0)
            raw = self.rfile.read(length).decode("utf-8", "replace") if length else ""
            result = service.handle_http({
                "rawPath": urlsplit(self.path).path,
                "requestContext": {"http": {"method": self.command}},
                "headers": dict(self.headers.items()),
                "body": raw,
            })
            body = result["body"].encode("utf-8")
            self.send_response(result["statusCode"])
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            print(time.strftime("%H:%M:%S"), self.command, self.path, result["statusCode"], result["body"][:120])
            sys.stdout.flush()

        do_GET = do_POST = _run

        def log_message(self, *a):
            pass

    print(f"Messages service on http://127.0.0.1:{args.port}  ({'stand-in Slack and Gmail' if args.fake else 'real accounts'})")
    print(f"Inbox: {inbox_url}   checks every {args.every} s")
    sys.stdout.flush()
    ThreadingHTTPServer(("127.0.0.1", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()

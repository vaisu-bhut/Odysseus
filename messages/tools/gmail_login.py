"""Signs in to your Google account once and gets a refresh token for the messages service.

    python tools/gmail_login.py --client-id <id> --client-secret <secret>
    python tools/gmail_login.py --client-id <id> --client-secret <secret> --label work

Before running: create an OAuth client of type "Desktop app" in Google Cloud (see README).
This opens Google's sign-in page in your browser. After you allow access, it prints the refresh
token, and (with --save-local) also stores everything in .local/config.json for local_server.py.

Several accounts: run it once per Google account, with the same client id and secret. The first
one is the main account; give each further one a short --label ("work", "school"). In Google's
page, pick the account you mean (sign out of the others, or use a private window, if needed).

Access asked for: read mail (gmail.readonly) and send mail (gmail.send), nothing else.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.server
import json
import os
import re
import secrets
import socket
import sys
import threading
import urllib.parse
import urllib.request
import webbrowser

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
SCOPES = "https://www.googleapis.com/auth/gmail.readonly https://www.googleapis.com/auth/gmail.send"
HERE = os.path.dirname(os.path.abspath(__file__))
LOCAL_CONFIG = os.path.join(HERE, "..", ".local", "config.json")


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--client-id", required=True)
    parser.add_argument("--client-secret", required=True)
    parser.add_argument("--label", default="main",
                        help="for a second or third account: a short name, 1-16 lowercase letters or digits (default: main)")
    parser.add_argument("--save-local", action="store_true", help="also write .local/config.json for local testing")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9]{1,16}", args.label):
        sys.exit("--label must be 1-16 lowercase letters or digits, for example: work")

    port = free_port()
    redirect = f"http://127.0.0.1:{port}"
    verifier = secrets.token_urlsafe(64)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    state = secrets.token_urlsafe(16)
    url = AUTH_URL + "?" + urllib.parse.urlencode({
        "client_id": args.client_id,
        "redirect_uri": redirect,
        "response_type": "code",
        "scope": SCOPES,
        "access_type": "offline",
        "prompt": "select_account consent",  # pick the account each time; always return a refresh token
        "code_challenge": challenge,
        "code_challenge_method": "S256",
        "state": state,
    })

    result: dict = {}

    class Catch(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            query = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(self.path).query))
            if query.get("state") != state:
                self.send_response(400)
                self.end_headers()
                self.wfile.write(b"State did not match. Close this tab and run the script again.")
                return
            result.update(query)
            self.send_response(200)
            self.send_header("content-type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write("Done. You can close this tab and go back to the terminal.".encode())

        def log_message(self, *a):
            pass

    server = http.server.HTTPServer(("127.0.0.1", port), Catch)
    threading.Thread(target=server.handle_request, daemon=True).start()
    print("Opening Google sign-in. If no browser opens, visit:\n" + url + "\n")
    webbrowser.open(url)
    while not result:
        threading.Event().wait(0.5)
    server.server_close()
    if "code" not in result:
        sys.exit("Sign-in was not completed: " + result.get("error", "unknown error"))

    body = urllib.parse.urlencode({
        "code": result["code"],
        "client_id": args.client_id,
        "client_secret": args.client_secret,
        "redirect_uri": redirect,
        "grant_type": "authorization_code",
        "code_verifier": verifier,
    }).encode()
    with urllib.request.urlopen(urllib.request.Request(TOKEN_URL, data=body, method="POST")) as resp:
        tokens = json.loads(resp.read())
    refresh = tokens.get("refresh_token")
    if not refresh:
        sys.exit("Google did not return a refresh token. Remove the app's access at myaccount.google.com/permissions and try again.")

    print("Refresh token:", refresh)
    print("Keep it private. It lets the messages service read and send your mail until you remove its access.")
    if args.label == "main":
        print("Store it with:  powershell -ExecutionPolicy Bypass -File tools\\put-secrets.ps1")
    else:
        print(f"Store it with:  powershell -ExecutionPolicy Bypass -File tools\\put-secrets.ps1 -GmailAccount {args.label}")
    if args.save_local:
        os.makedirs(os.path.dirname(LOCAL_CONFIG), exist_ok=True)
        config = json.load(open(LOCAL_CONFIG, encoding="utf-8")) if os.path.exists(LOCAL_CONFIG) else {}
        gmail = config.setdefault("gmail", {})
        gmail.update(clientId=args.client_id, clientSecret=args.client_secret)
        if args.label == "main":
            gmail["refreshToken"] = refresh
        else:
            gmail.setdefault("accounts", {})[args.label] = refresh
        with open(LOCAL_CONFIG, "w", encoding="utf-8") as f:
            json.dump(config, f, indent=1)
        print("Saved to", os.path.normpath(LOCAL_CONFIG))


if __name__ == "__main__":
    main()

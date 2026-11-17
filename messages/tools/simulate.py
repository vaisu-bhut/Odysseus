"""Sends test messages into the local messages service started with --fake.

    python tools/simulate.py slack --sender Priya --text "Can you look at the deck?"
    python tools/simulate.py slack --sender Marco --text "<@UME> review please" --where channel --channel general
    python tools/simulate.py gmail --sender "Landlord <landlord@example.com>" --subject Heater --body "Thursday at 10?"
    python tools/simulate.py gmail --sender "Shop <deals@shop.com>" --subject "50% off" --body sale --category promotions
    python tools/simulate.py sent          shows the replies the stand-ins "sent"
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
LOCAL = os.path.join(HERE, "..", ".local")
sys.path.insert(0, os.path.join(HERE, "..", "src"))

import slack as sl  # noqa: E402
from fakes import FakeGmailApi  # noqa: E402

SECRET = "local-fake-signing-secret"  # matches local_server.py --fake


def slack(args) -> None:
    names_path = os.path.join(LOCAL, "fake-slack-names.json")
    names = json.load(open(names_path, encoding="utf-8")) if os.path.exists(names_path) else {}
    user_id = next((k for k, v in names.items() if v == args.sender and k.startswith("U")), None)
    if not user_id:
        user_id = "U" + uuid.uuid4().hex[:8].upper()
        names[user_id] = args.sender
    channel = {"dm": "D" + user_id[1:], "group": "G" + user_id[1:]}.get(args.where, "C" + args.channel.upper()[:8])
    if args.where == "channel":
        names[channel] = args.channel
    os.makedirs(LOCAL, exist_ok=True)
    with open(names_path, "w", encoding="utf-8") as f:
        json.dump(names, f, indent=1)
    payload = {
        "type": "event_callback",
        "event_id": "Ev" + uuid.uuid4().hex[:10].upper(),
        "event": {
            "type": "message", "user": user_id, "text": args.text, "channel": channel,
            "channel_type": {"dm": "im", "group": "mpim", "channel": "channel"}[args.where],
            "ts": f"{time.time():.6f}",
        },
    }
    body = json.dumps(payload)
    ts = int(time.time())
    req = urllib.request.Request(f"http://127.0.0.1:{args.port}/slack/events", data=body.encode(), method="POST", headers={
        "Content-Type": "application/json", "X-Slack-Request-Timestamp": str(ts), "X-Slack-Signature": sl.sign(SECRET, body, ts)})
    with urllib.request.urlopen(req, timeout=10) as resp:
        print(resp.status, resp.read().decode())


def gmail(args) -> None:
    labels = {"primary": ["CATEGORY_PERSONAL"], "promotions": ["CATEGORY_PROMOTIONS"],
              "social": ["CATEGORY_SOCIAL"], "updates": ["CATEGORY_UPDATES"]}[args.category]
    extra = {"List-Unsubscribe": "<mailto:unsubscribe@example.com>"} if args.newsletter else None
    os.makedirs(LOCAL, exist_ok=True)
    box = FakeGmailApi(os.path.join(LOCAL, "fake-gmail.json"))
    message_id = box.add(args.sender, args.subject, args.body, labels, extra)
    print("Added to the stand-in mailbox:", message_id, "(picked up at the next check)")


def sent(_args) -> None:
    slack_sent = os.path.join(LOCAL, "fake-slack-sent.json")
    if os.path.exists(slack_sent):
        for r in json.load(open(slack_sent, encoding="utf-8")):
            print("Slack ->", r["channel"], ("(thread)" if r.get("thread_ts") else ""), ":", r["text"])
    box_path = os.path.join(LOCAL, "fake-gmail.json")
    if os.path.exists(box_path):
        for r in json.load(open(box_path, encoding="utf-8")).get("sent", []):
            print("Gmail ->", r["to"], "|", r["subject"], "|", r["text"])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("slack")
    s.add_argument("--sender", required=True)
    s.add_argument("--text", required=True)
    s.add_argument("--where", choices=["dm", "group", "channel"], default="dm")
    s.add_argument("--channel", default="general")
    s.add_argument("--port", type=int, default=8788)
    g = sub.add_parser("gmail")
    g.add_argument("--sender", required=True)
    g.add_argument("--subject", required=True)
    g.add_argument("--body", default="")
    g.add_argument("--category", choices=["primary", "promotions", "social", "updates"], default="primary")
    g.add_argument("--newsletter", action="store_true")
    sub.add_parser("sent")
    args = parser.parse_args()
    {"slack": slack, "gmail": gmail, "sent": sent}[args.cmd](args)


if __name__ == "__main__":
    main()

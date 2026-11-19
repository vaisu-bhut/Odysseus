"""The calm part: decide whether a message reaches the phone now, later (digest), or never.

Order: muted people are dropped; people on your list come through now; then the platform's own
rules; finally urgent words lift "later" to "now". Rules live in rules.json next to this file.
"""

from __future__ import annotations

import json
import os
import re

NOW, LATER, DROP = "now", "later", "drop"
_BRACKETED = re.compile(r"<([^<>]*@[^<>]*)>")


def load_rules(path: str | None = None) -> dict:
    path = path or os.path.join(os.path.dirname(os.path.abspath(__file__)), "rules.json")
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _matches(entries: list[str], name: str, address: str) -> bool:
    name, address = name.lower(), address.lower()
    for entry in entries:
        entry = (entry or "").strip().lower()
        if not entry:
            continue
        if "@" not in entry:
            if entry in name or entry in address:  # a part of a name is enough
                return True
            continue
        # An address is checked against the real address only, never the display name, which
        # anyone can set: a whole address, a domain ("@company.com") or a start ("noreply@").
        bracketed = _BRACKETED.search(entry)
        entry = bracketed.group(1).strip() if bracketed else entry
        if entry.startswith("@"):
            hit = address.endswith(entry)
        elif entry.endswith("@"):
            hit = address.startswith(entry)
        else:
            hit = address == entry
        if hit:
            return True
    return False


def classify(rules: dict, platform: str, who: str, text: str, kind: str, labels: list[str] | None = None,
             bulk: bool = False, address: str = "") -> str:
    """
    who      the sender's name as shown (Slack name, or the mail's display name)
    address  gmail: the sender's real address
    kind     slack: "dm", "group", "mention", "thread", "broadcast"; gmail: "mail"
    labels   gmail label ids (categories)
    bulk     gmail: has an unsubscribe link or a bulk/list header
    """
    if _matches(rules.get("muted", []), who, address):
        return DROP
    if _matches(rules.get("people", []), who, address):
        return NOW

    if platform == "slack":
        slack = rules.get("slack", {})
        decision = {"dm": slack.get("directMessages", NOW),
                    "group": slack.get("groupMessages", LATER),
                    "mention": slack.get("mentions", NOW),
                    "thread": slack.get("threads", NOW),
                    "broadcast": slack.get("broadcasts", LATER)}.get(kind, DROP)
    elif platform == "gmail":
        gmail = rules.get("gmail", {})
        if set(labels or []) & set(gmail.get("dropCategories", [])):
            return DROP
        if bulk and gmail.get("dropBulk", True):
            return DROP
        decision = gmail.get("inbox", LATER)
    else:
        decision = LATER

    if decision == LATER:
        lowered = text.lower()
        if any(w and w.lower() in lowered for w in rules.get("urgentWords", [])):
            return NOW
    return decision if decision in (NOW, LATER, DROP) else LATER

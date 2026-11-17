"""The calm part: decide whether a message reaches the phone now, later (digest), or never.

Order: muted people are dropped; people on your list come through now; then the platform's own
rules; finally urgent words lift "later" to "now". Rules live in rules.json next to this file.
"""

from __future__ import annotations

import json
import os

NOW, LATER, DROP = "now", "later", "drop"


def load_rules(path: str | None = None) -> dict:
    path = path or os.path.join(os.path.dirname(os.path.abspath(__file__)), "rules.json")
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _matches(names: list[str], who: str) -> bool:
    who = who.lower()
    return any(n and n.lower() in who for n in names)


def classify(rules: dict, platform: str, who: str, text: str, kind: str, labels: list[str] | None = None,
             bulk: bool = False) -> str:
    """
    who    sender name and address, e.g. "Priya Shah <priya@example.com>"
    kind   slack: "dm", "group", "mention", "thread", "broadcast"; gmail: "mail"
    labels gmail label ids (categories)
    bulk   gmail: has an unsubscribe link or a bulk/list header
    """
    if _matches(rules.get("muted", []), who):
        return DROP
    if _matches(rules.get("people", []), who):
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

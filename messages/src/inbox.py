"""Talks to the notifications inbox with the messages token (scopes: deliver, outbox)."""

from __future__ import annotations

import net


class InboxClient:
    def __init__(self, url: str, token: str):
        self.url = url.rstrip("/")
        self.headers = {"Authorization": f"Bearer {token}"}

    def deliver(self, message: dict) -> dict:
        return net.request("POST", self.url + "/deliver", headers=self.headers, json_body=message)

    def pending_replies(self) -> list[dict]:
        return net.request("GET", self.url + "/replies/pending", headers=self.headers).get("replies", [])

    def report(self, key: str, ok: bool, error: str = "", retry: bool = False) -> None:
        net.request("POST", f"{self.url}/replies/{key}/result", headers=self.headers,
                    json_body={"ok": ok, "error": error, "retry": retry})

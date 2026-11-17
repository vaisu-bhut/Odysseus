"""Message storage: DynamoDB in AWS, a JSON file when running on a PC for testing.

Both stores keep the same shape. In DynamoDB, messages live under partition "inbox" with the
message key as sort key, and each message id also gets a small "ids" record so a retried send
is recognised and not stored twice. Both records expire through DynamoDB's TTL.
"""

from __future__ import annotations

import json
import os
import threading
from decimal import Decimal

INBOX = "inbox"
IDS = "ids"


class DynamoStore:
    def __init__(self, table_name: str):
        import boto3  # bundled with the Lambda Python runtime

        self.table = boto3.resource("dynamodb").Table(table_name)

    def put_once(self, item: dict) -> tuple[dict, bool]:
        from botocore.exceptions import ClientError

        try:
            self.table.put_item(
                Item={"pk": IDS, "sk": item["id"], "key": item["key"], "expiresAt": item["expiresAt"]},
                ConditionExpression="attribute_not_exists(sk)",
            )
        except ClientError as exc:
            if exc.response.get("Error", {}).get("Code") != "ConditionalCheckFailedException":
                raise
            seen = self.table.get_item(Key={"pk": IDS, "sk": item["id"]}).get("Item")
            existing = self.table.get_item(Key={"pk": INBOX, "sk": seen["key"]}).get("Item") if seen else None
            if existing:
                return _plain(existing), False
            # The message itself was dismissed already; report the original key without storing again.
            return {**item, "key": seen["key"] if seen else item["key"]}, False
        self.table.put_item(Item={"pk": INBOX, "sk": item["key"], **item})
        return item, True

    def list_after(self, after: str, limit: int) -> tuple[list[dict], bool]:
        from boto3.dynamodb.conditions import Key

        condition = Key("pk").eq(INBOX)
        if after:
            condition = condition & Key("sk").gt(after)
        result = self.table.query(KeyConditionExpression=condition, Limit=limit, ScanIndexForward=True)
        return [_plain(i) for i in result.get("Items", [])], "LastEvaluatedKey" in result

    def delete(self, key: str) -> None:
        self.table.delete_item(Key={"pk": INBOX, "sk": key})


class FileStore:
    """Same behaviour, kept in memory and saved to a JSON file. For local testing only."""

    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.messages: dict[str, dict] = {}
        self.ids: dict[str, str] = {}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
            self.messages = {m["key"]: m for m in data.get("messages", [])}
            self.ids = data.get("ids", {})

    def put_once(self, item: dict) -> tuple[dict, bool]:
        with self.lock:
            if item["id"] in self.ids:
                existing = self.messages.get(self.ids[item["id"]])
                return (dict(existing) if existing else {**item, "key": self.ids[item["id"]]}), False
            self.ids[item["id"]] = item["key"]
            self.messages[item["key"]] = dict(item)
            self._save()
            return dict(item), True

    def list_after(self, after: str, limit: int) -> tuple[list[dict], bool]:
        with self.lock:
            keys = sorted(k for k in self.messages if k > after)
            return [dict(self.messages[k]) for k in keys[:limit]], len(keys) > limit

    def delete(self, key: str) -> None:
        with self.lock:
            self.messages.pop(key, None)
            self._save()

    def _save(self) -> None:
        if not self.path:
            return
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"messages": list(self.messages.values()), "ids": self.ids}, f, indent=1)
        os.replace(tmp, self.path)


def _plain(item: dict) -> dict:
    """DynamoDB returns numbers as Decimal; turn them back into ints and drop the table keys."""
    out = {}
    for k, v in item.items():
        if k in ("pk", "sk"):
            continue
        out[k] = int(v) if isinstance(v, Decimal) else v
    return out

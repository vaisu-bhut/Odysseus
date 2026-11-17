"""Storage for notes: DynamoDB in AWS, a JSON file when running on a PC for testing.

One record per note (key "pk" = the note id), holding its latest version. Every record also
carries its place in the change feed ("changed" = the server time it arrived, then the id) under
a constant "feed" value; a secondary index on (feed, changed) lists notes in the order they
changed, so the PC only reads what is new since its last look.

A deleted note is kept as a "tombstone" for a while (DynamoDB's TTL, attribute expiresAt), so
every PC learns it is gone. Live notes never expire.
"""

from __future__ import annotations

import json
import os
import threading
from decimal import Decimal

FEED = "notes"
INDEX = "byChange"


class DynamoStore:
    def __init__(self, table_name: str):
        import boto3  # bundled with the Lambda Python runtime

        self.table = boto3.resource("dynamodb").Table(table_name)

    def get(self, note_id: str) -> dict | None:
        found = self.table.get_item(Key={"pk": note_id}, ConsistentRead=True).get("Item")
        return _plain(found) if found else None

    def put_if_newer(self, item: dict) -> tuple[dict, bool]:
        """Writes the note unless the stored one has the same or a higher version.
        Returns (what is stored now, whether this write happened)."""
        from botocore.exceptions import ClientError

        try:
            self.table.put_item(
                Item=_to_dynamo({"pk": item["id"], "feed": FEED, **item}),
                ConditionExpression="attribute_not_exists(#pk) OR #v < :v",
                ExpressionAttributeNames={"#pk": "pk", "#v": "version"},
                ExpressionAttributeValues={":v": item["version"]},
            )
            return item, True
        except ClientError as exc:
            if exc.response.get("Error", {}).get("Code") != "ConditionalCheckFailedException":
                raise
            return self.get(item["id"]) or item, False

    def changed_after(self, after: str, limit: int) -> tuple[list[dict], bool]:
        from boto3.dynamodb.conditions import Key

        condition = Key("feed").eq(FEED)
        if after:
            condition = condition & Key("changed").gt(after)
        result = self.table.query(IndexName=INDEX, KeyConditionExpression=condition, Limit=limit,
                                  ScanIndexForward=True)
        return [_plain(i) for i in result.get("Items", [])], "LastEvaluatedKey" in result


class FileStore:
    """Same behaviour, kept in memory and saved to a JSON file. For local testing only."""

    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.notes: dict[str, dict] = {}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                self.notes = {n["id"]: n for n in json.load(f).get("notes", [])}

    def get(self, note_id: str) -> dict | None:
        with self.lock:
            found = self.notes.get(note_id)
            return json.loads(json.dumps(found)) if found else None

    def put_if_newer(self, item: dict) -> tuple[dict, bool]:
        with self.lock:
            current = self.notes.get(item["id"])
            if current and current["version"] >= item["version"]:
                return json.loads(json.dumps(current)), False
            self.notes[item["id"]] = json.loads(json.dumps(item))
            self._save()
            return item, True

    def changed_after(self, after: str, limit: int) -> tuple[list[dict], bool]:
        with self.lock:
            newer = sorted((n for n in self.notes.values() if n["changed"] > after), key=lambda n: n["changed"])
            return json.loads(json.dumps(newer[:limit])), len(newer) > limit

    def _save(self) -> None:
        if not self.path:
            return
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"notes": list(self.notes.values())}, f, indent=1)
        os.replace(tmp, self.path)


def _plain(item: dict) -> dict:
    """DynamoDB returns numbers as Decimal; turn them back into ints and drop the table keys."""
    return {k: _undecimal(v) for k, v in item.items() if k not in ("pk", "feed")}


def _undecimal(value):
    if isinstance(value, Decimal):
        return int(value) if value == value.to_integral_value() else float(value)
    if isinstance(value, dict):
        return {k: _undecimal(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_undecimal(v) for v in value]
    return value


def _to_dynamo(value):
    """DynamoDB rejects Python floats."""
    if isinstance(value, float):
        return Decimal(str(value))
    if isinstance(value, dict):
        return {k: _to_dynamo(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_to_dynamo(v) for v in value]
    return value

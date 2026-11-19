"""Storage: DynamoDB in AWS, a JSON file when running on a PC for testing.

Records live in "boxes" (the DynamoDB partition key):
    inbox    notes sent from the phone to the PC
    phone    messages from Gmail, Slack and others, on their way to the phone
    replies  replies written on the phone, and whether each was sent
    outbox   one small pointer per reply still waiting to be sent, removed once it is settled,
             so the waiting ones are found at once however many old replies there are
Within a box the sort key is the record key ("<13-digit ms>_<id>"), so a box reads in time order.
Every record id also gets a small "ids" record per box ("<box>#<id>"), so a retried send is
recognised and not stored twice, while the same id in another box (a note and a Slack message,
say) is still stored. Everything expires through DynamoDB's TTL (attribute expiresAt).
"""

from __future__ import annotations

import json
import os
import threading
from decimal import Decimal

INBOX = "inbox"
PHONE = "phone"
REPLIES = "replies"
OUTBOX = "outbox"
IDS = "ids"


class DynamoStore:
    def __init__(self, table_name: str):
        import boto3  # bundled with the Lambda Python runtime

        self.table = boto3.resource("dynamodb").Table(table_name)

    def put_once(self, item: dict, box: str = INBOX) -> tuple[dict, bool]:
        """Stores the record and its "ids" record in one transaction: both are written or neither.
        (Two separate writes could stop half-way, leaving an id that looks stored while the record
        is missing; every retry would then be told "already have it" and the message lost.)"""
        from boto3.dynamodb.types import TypeSerializer
        from botocore.exceptions import ClientError

        # An "ids" record from before they were kept per box is keyed by the id alone. It still
        # counts, but only for its own box (and it expires like everything else).
        legacy = self.table.get_item(Key={"pk": IDS, "sk": item["id"]}, ConsistentRead=True).get("Item")
        if legacy and legacy.get("box") == box:
            return self._already_stored(item, box, legacy["key"]), False

        typed = TypeSerializer().serialize
        ids_key = f"{box}#{item['id']}"
        ids_record = {"pk": IDS, "sk": ids_key, "key": item["key"], "box": box, "expiresAt": item["expiresAt"]}
        record = {"pk": box, "sk": item["key"], **item}
        try:
            self.table.meta.client.transact_write_items(TransactItems=[
                {"Put": {"TableName": self.table.name,
                         "Item": {k: typed(v) for k, v in _to_dynamo(ids_record).items()},
                         "ConditionExpression": "attribute_not_exists(sk)"}},
                {"Put": {"TableName": self.table.name,
                         "Item": {k: typed(v) for k, v in _to_dynamo(record).items()}}},
            ])
        except ClientError as exc:
            reasons = exc.response.get("CancellationReasons") or []
            seen_before = (exc.response.get("Error", {}).get("Code") == "TransactionCanceledException"
                           and bool(reasons) and reasons[0].get("Code") == "ConditionalCheckFailed")
            if not seen_before:
                raise  # throttled or a clash: nothing was written, the caller gets an error and retries
            seen = self.table.get_item(Key={"pk": IDS, "sk": ids_key}, ConsistentRead=True).get("Item")
            return self._already_stored(item, box, seen["key"] if seen else item["key"]), False
        return item, True

    def _already_stored(self, item: dict, box: str, key: str) -> dict:
        existing = self.table.get_item(Key={"pk": box, "sk": key}, ConsistentRead=True).get("Item")
        if existing:
            return _plain(existing)
        # Already dismissed or expired: report the original key without storing again.
        return {**item, "key": key}

    def get(self, key: str, box: str) -> dict | None:
        # Strongly consistent: a record written a moment ago must never look missing, because
        # "missing" leads to deleting its outbox pointer or refusing a reply.
        found = self.table.get_item(Key={"pk": box, "sk": key}, ConsistentRead=True).get("Item")
        return _plain(found) if found else None

    def save(self, item: dict, box: str) -> None:
        self.table.put_item(Item=_to_dynamo({"pk": box, "sk": item["key"], **item}))

    def save_if_unchanged(self, item: dict, box: str, status: str, attempts: int) -> bool:
        """Writes the record only if the stored one still has this status and number of attempts,
        so two reports about the same reply cannot overwrite each other. False when it changed."""
        from botocore.exceptions import ClientError

        # No attempts stored counts as 0, as everywhere else.
        condition = "#s = :s AND #a = :a" if attempts else "#s = :s AND (attribute_not_exists(#a) OR #a = :a)"
        try:
            self.table.put_item(
                Item=_to_dynamo({"pk": box, "sk": item["key"], **item}),
                ConditionExpression=condition,
                ExpressionAttributeNames={"#s": "status", "#a": "attempts"},
                ExpressionAttributeValues={":s": status, ":a": attempts},
            )
        except ClientError as exc:
            if exc.response.get("Error", {}).get("Code") != "ConditionalCheckFailedException":
                raise
            return False
        return True

    def list_after(self, after: str, limit: int, box: str = INBOX) -> tuple[list[dict], bool]:
        from boto3.dynamodb.conditions import Key

        condition = Key("pk").eq(box)
        if after:
            condition = condition & Key("sk").gt(after)
        # Strongly consistent (possible because this reads the table itself, not an index): a note
        # dismissed a moment ago must not come back on the PC.
        result = self.table.query(KeyConditionExpression=condition, Limit=limit, ScanIndexForward=True,
                                  ConsistentRead=True)
        return [_plain(i) for i in result.get("Items", [])], "LastEvaluatedKey" in result

    def delete(self, key: str, box: str = INBOX) -> None:
        self.table.delete_item(Key={"pk": box, "sk": key})


class FileStore:
    """Same behaviour, kept in memory and saved to a JSON file. For local testing only."""

    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.boxes: dict[str, dict[str, dict]] = {}
        self.ids: dict[str, str] = {}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
            # Files from before boxes existed held only the PC inbox.
            if "messages" in data:
                self.boxes[INBOX] = {m["key"]: m for m in data["messages"]}
            for box, items in data.get("boxes", {}).items():
                self.boxes[box] = {m["key"]: m for m in items}
            for name, key in data.get("ids", {}).items():
                if "#" not in name:
                    # From before ids were kept per box: it belongs to the box that holds its
                    # record, or to the PC inbox when that is gone (dismissed notes are the only
                    # records this store removes).
                    name = next((f"{b}#{name}" for b in (PHONE, REPLIES) if key in self.boxes.get(b, {})),
                                f"{INBOX}#{name}")
                self.ids[name] = key

    def _box(self, box: str) -> dict[str, dict]:
        return self.boxes.setdefault(box, {})

    def put_once(self, item: dict, box: str = INBOX) -> tuple[dict, bool]:
        with self.lock:
            ids_key = f"{box}#{item['id']}"
            if ids_key in self.ids:
                existing = self._box(box).get(self.ids[ids_key])
                return (_copy(existing) if existing else {**item, "key": self.ids[ids_key]}), False
            self.ids[ids_key] = item["key"]
            self._box(box)[item["key"]] = _copy(item)
            self._save()
            return _copy(item), True

    def get(self, key: str, box: str) -> dict | None:
        with self.lock:
            found = self._box(box).get(key)
            return _copy(found) if found else None

    def save(self, item: dict, box: str) -> None:
        with self.lock:
            self._box(box)[item["key"]] = _copy(item)
            self._save()

    def save_if_unchanged(self, item: dict, box: str, status: str, attempts: int) -> bool:
        with self.lock:
            current = self._box(box).get(item["key"])
            if not current or current.get("status") != status or current.get("attempts", 0) != attempts:
                return False
            self._box(box)[item["key"]] = _copy(item)
            self._save()
            return True

    def list_after(self, after: str, limit: int, box: str = INBOX) -> tuple[list[dict], bool]:
        with self.lock:
            items = self._box(box)
            keys = sorted(k for k in items if k > after)
            return [_copy(items[k]) for k in keys[:limit]], len(keys) > limit

    def delete(self, key: str, box: str = INBOX) -> None:
        with self.lock:
            self._box(box).pop(key, None)
            self._save()

    def _save(self) -> None:
        if not self.path:
            return
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"boxes": {b: list(v.values()) for b, v in self.boxes.items()}, "ids": self.ids}, f, indent=1)
        os.replace(tmp, self.path)


def _copy(item: dict) -> dict:
    return json.loads(json.dumps(item))


def _plain(item: dict) -> dict:
    """DynamoDB returns numbers as Decimal; turn them back into ints and drop the table keys."""
    return {k: _undecimal(v) for k, v in item.items() if k not in ("pk", "sk")}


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

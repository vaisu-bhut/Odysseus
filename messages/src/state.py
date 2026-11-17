"""Small key/value state: where Gmail reading left off, cached Slack names, Slack threads you
follow, and messages waiting for the inbox to come back.
DynamoDB in AWS (table with key "k"), a JSON file locally. Values can expire.

Besides plain values there are sets (add / remove / members), changed atomically, so two Lambda
copies running at once never lose each other's entries. The waiting-message queue uses one."""

from __future__ import annotations

import json
import os
import threading
import time


class DynamoState:
    def __init__(self, table_name: str):
        import boto3

        self.table = boto3.resource("dynamodb").Table(table_name)

    def get(self, key: str, consistent: bool = False):
        """consistent: read the latest write for sure (costs twice as much); used where a value
        that looks missing would lead to deleting or resending something."""
        item = self.table.get_item(Key={"k": key}, ConsistentRead=consistent).get("Item")
        if not item or "v" not in item or (item.get("expiresAt") and int(item["expiresAt"]) <= time.time()):
            return None
        return json.loads(item["v"])

    def put(self, key: str, value, ttl_seconds: int | None = None) -> None:
        item = {"k": key, "v": json.dumps(value)}
        if ttl_seconds:
            item["expiresAt"] = int(time.time()) + ttl_seconds
        self.table.put_item(Item=item)

    def claim(self, key: str, ttl_seconds: int) -> bool:
        """Takes a short lock: True for exactly one caller until it is released or runs out."""
        from botocore.exceptions import ClientError

        now = int(time.time())
        try:
            self.table.put_item(
                Item={"k": key, "v": json.dumps(True), "expiresAt": now + ttl_seconds},
                ConditionExpression="attribute_not_exists(k) OR expiresAt < :now",
                ExpressionAttributeValues={":now": now},
            )
            return True
        except ClientError as exc:
            if exc.response.get("Error", {}).get("Code") == "ConditionalCheckFailedException":
                return False
            raise

    def delete(self, key: str) -> None:
        self.table.delete_item(Key={"k": key})

    def add(self, key: str, member: str) -> None:
        self.table.update_item(Key={"k": key}, UpdateExpression="ADD m :one",
                               ExpressionAttributeValues={":one": {member}})

    def remove(self, key: str, member: str) -> None:
        self.table.update_item(Key={"k": key}, UpdateExpression="DELETE m :one",
                               ExpressionAttributeValues={":one": {member}})

    def members(self, key: str) -> list[str]:
        item = self.table.get_item(Key={"k": key}, ConsistentRead=True).get("Item") or {}
        return sorted(item.get("m") or [])


class FileState:
    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.data: dict[str, dict] = {}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                self.data = json.load(f)

    def get(self, key: str, consistent: bool = False):  # noqa: ARG002 (a file is always consistent)
        with self.lock:
            item = self.data.get(key)
            if not item or "v" not in item or (item.get("expiresAt") and item["expiresAt"] <= time.time()):
                return None
            return item["v"]

    def put(self, key: str, value, ttl_seconds: int | None = None) -> None:
        with self.lock:
            self.data[key] = {"v": value, **({"expiresAt": time.time() + ttl_seconds} if ttl_seconds else {})}
            self._save()

    def claim(self, key: str, ttl_seconds: int) -> bool:
        with self.lock:
            item = self.data.get(key)
            if item and item.get("expiresAt", 0) > time.time():
                return False
            self.data[key] = {"v": True, "expiresAt": time.time() + ttl_seconds}
            self._save()
            return True

    def delete(self, key: str) -> None:
        with self.lock:
            if self.data.pop(key, None) is not None:
                self._save()

    def add(self, key: str, member: str) -> None:
        with self.lock:
            members = set(self.data.get(key, {}).get("m", []))
            members.add(member)
            self.data[key] = {"m": sorted(members)}
            self._save()

    def remove(self, key: str, member: str) -> None:
        with self.lock:
            members = set(self.data.get(key, {}).get("m", []))
            members.discard(member)
            self.data[key] = {"m": sorted(members)}
            self._save()

    def members(self, key: str) -> list[str]:
        with self.lock:
            return list(self.data.get(key, {}).get("m", []))

    def _save(self) -> None:
        if self.path:
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.data, f, indent=1)
            os.replace(tmp, self.path)

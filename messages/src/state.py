"""Small key/value state: where Gmail reading left off, cached Slack names.
DynamoDB in AWS (table with key "k"), a JSON file locally. Values can expire."""

from __future__ import annotations

import json
import os
import threading
import time


class DynamoState:
    def __init__(self, table_name: str):
        import boto3

        self.table = boto3.resource("dynamodb").Table(table_name)

    def get(self, key: str):
        item = self.table.get_item(Key={"k": key}).get("Item")
        if not item or (item.get("expiresAt") and int(item["expiresAt"]) <= time.time()):
            return None
        return json.loads(item["v"])

    def put(self, key: str, value, ttl_seconds: int | None = None) -> None:
        item = {"k": key, "v": json.dumps(value)}
        if ttl_seconds:
            item["expiresAt"] = int(time.time()) + ttl_seconds
        self.table.put_item(Item=item)


class FileState:
    def __init__(self, path: str | None = None):
        self.path = path
        self.lock = threading.Lock()
        self.data: dict[str, dict] = {}
        if path and os.path.exists(path):
            with open(path, encoding="utf-8") as f:
                self.data = json.load(f)

    def get(self, key: str):
        with self.lock:
            item = self.data.get(key)
            if not item or (item.get("expiresAt") and item["expiresAt"] <= time.time()):
                return None
            return item["v"]

    def put(self, key: str, value, ttl_seconds: int | None = None) -> None:
        with self.lock:
            self.data[key] = {"v": value, **({"expiresAt": time.time() + ttl_seconds} if ttl_seconds else {})}
            if self.path:
                tmp = self.path + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    json.dump(self.data, f, indent=1)
                os.replace(tmp, self.path)

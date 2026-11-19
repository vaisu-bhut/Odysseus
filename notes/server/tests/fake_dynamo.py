"""A small in-memory stand-in for the notes DynamoDB table and its change index, enough to run
store.DynamoStore without AWS. When boto3 is not installed, minimal stand-ins for the few boto3
and botocore names DynamoStore imports are installed; with boto3 installed the real ones are used.
"""

from __future__ import annotations

import sys
import types
from decimal import Decimal


class _Cond:
    def __init__(self, parts):
        self.parts = parts

    def __and__(self, other):
        return _Cond(self.parts + other.parts)


def _install_stubs() -> None:
    try:
        import boto3.dynamodb.conditions  # noqa: F401
        import botocore.exceptions  # noqa: F401
        return
    except ImportError:
        pass

    class ClientError(Exception):
        def __init__(self, error_response, operation_name):
            super().__init__(f"{error_response.get('Error', {}).get('Code')} in {operation_name}")
            self.response = error_response

    class Key:
        def __init__(self, name):
            self.name = name

        def eq(self, value):
            return _Cond([(self.name, "eq", value)])

        def gt(self, value):
            return _Cond([(self.name, "gt", value)])

    modules = {name: types.ModuleType(name) for name in (
        "boto3", "boto3.dynamodb", "boto3.dynamodb.conditions", "botocore", "botocore.exceptions")}
    modules["boto3.dynamodb.conditions"].Key = Key
    modules["botocore.exceptions"].ClientError = ClientError
    sys.modules.update(modules)


_install_stubs()

from botocore.exceptions import ClientError  # noqa: E402


def _parts(condition):
    """(attribute, op, value) from a stand-in or a real boto3 key condition."""
    if hasattr(condition, "parts"):
        return condition.parts
    # Real boto3: And(Equals(Key, v), GreaterThan(Key, v)) or a single comparison.
    if condition.expression_operator == "AND":
        return [p for c in condition._values for p in _parts(c)]
    op = {"=": "eq", ">": "gt"}[condition.expression_operator]
    key, value = condition._values
    return [(key.name, op, value)]


class FakeTable:
    """Set lose_next_reply to make the next write land while the caller is told its version check
    failed: what botocore reports when the reply to a write was lost and its retry found the write
    already there."""

    def __init__(self):
        self.items: dict[str, dict] = {}
        self.lose_next_reply = False

    def get_item(self, Key, ConsistentRead=False):
        found = self.items.get(Key["pk"])
        return {"Item": dict(found)} if found else {}

    def put_item(self, Item, ConditionExpression=None, ExpressionAttributeNames=None, ExpressionAttributeValues=None):
        current = self.items.get(Item["pk"])
        if ConditionExpression:
            assert ConditionExpression == "attribute_not_exists(#pk) OR #v < :v", ConditionExpression
            assert ExpressionAttributeNames == {"#pk": "pk", "#v": "version"}
            if current is not None and not Decimal(current["version"]) < Decimal(ExpressionAttributeValues[":v"]):
                raise ClientError({"Error": {"Code": "ConditionalCheckFailedException"}}, "PutItem")
        # Like the real table: numbers come back as Decimal.
        self.items[Item["pk"]] = {k: (Decimal(v) if isinstance(v, int) and not isinstance(v, bool) else v)
                                  for k, v in Item.items()}
        if self.lose_next_reply:
            self.lose_next_reply = False
            raise ClientError({"Error": {"Code": "ConditionalCheckFailedException"}}, "PutItem")
        return {}

    def query(self, IndexName, KeyConditionExpression, Limit, ScanIndexForward=True):
        assert IndexName == "byChange"
        parts = _parts(KeyConditionExpression)
        feed = next(v for a, op, v in parts if a == "feed")
        after = next((v for a, op, v in parts if a == "changed" and op == "gt"), None)
        rows = sorted((i for i in self.items.values() if i.get("feed") == feed and (after is None or i["changed"] > after)),
                      key=lambda i: i["changed"])
        out = {"Items": [dict(i) for i in rows[:Limit]]}
        if len(rows) > Limit:
            out["LastEvaluatedKey"] = {"feed": feed, "changed": rows[Limit - 1]["changed"]}
        return out

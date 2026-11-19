"""A small in-memory stand-in for a DynamoDB table, enough to run store.DynamoStore without AWS.

When boto3 is not installed (it is not needed anywhere else on the PC), minimal stand-ins for the
few boto3 and botocore names DynamoStore imports are installed. With boto3 installed, the real
TypeSerializer and ClientError are used.
"""

from __future__ import annotations

import sys
import types
from decimal import Decimal


def _install_stubs() -> None:
    try:
        import boto3.dynamodb.types  # noqa: F401
        import botocore.exceptions  # noqa: F401
        return
    except ImportError:
        pass

    class ClientError(Exception):
        def __init__(self, error_response, operation_name):
            super().__init__(f"{error_response.get('Error', {}).get('Code')} in {operation_name}")
            self.response = error_response
            self.operation_name = operation_name

    class TypeSerializer:
        def serialize(self, v):
            if v is None:
                return {"NULL": True}
            if isinstance(v, bool):
                return {"BOOL": v}
            if isinstance(v, (int, Decimal)):
                return {"N": str(v)}
            if isinstance(v, str):
                return {"S": v}
            if isinstance(v, dict):
                return {"M": {k: self.serialize(x) for k, x in v.items()}}
            if isinstance(v, (list, tuple)):
                return {"L": [self.serialize(x) for x in v]}
            raise TypeError(f"Unsupported type {type(v).__name__}")  # like boto3: no floats

    class Key:
        def __init__(self, name):
            self.name = name

        def eq(self, value):
            return _Cond([(self.name, "eq", value)])

        def gt(self, value):
            return _Cond([(self.name, "gt", value)])

    modules = {name: types.ModuleType(name) for name in (
        "boto3", "boto3.dynamodb", "boto3.dynamodb.types", "boto3.dynamodb.conditions",
        "botocore", "botocore.exceptions")}
    modules["boto3.dynamodb.types"].TypeSerializer = TypeSerializer
    modules["boto3.dynamodb.conditions"].Key = Key
    modules["botocore.exceptions"].ClientError = ClientError
    sys.modules.update(modules)


class _Cond:
    def __init__(self, parts):
        self.parts = parts

    def __and__(self, other):
        return _Cond(self.parts + other.parts)


_install_stubs()

from botocore.exceptions import ClientError  # noqa: E402


def _plain(v):
    """Low-level typed value -> what the boto3 Table resource returns (numbers as Decimal)."""
    (kind, x), = v.items()
    if kind == "S":
        return x
    if kind == "N":
        return Decimal(x)
    if kind == "BOOL":
        return x
    if kind == "NULL":
        return None
    if kind == "M":
        return {k: _plain(y) for k, y in x.items()}
    if kind == "L":
        return [_plain(y) for y in x]
    raise TypeError(kind)


class _Client:
    def __init__(self, table):
        self.table = table

    def transact_write_items(self, TransactItems):
        t = self.table
        t.transactions += 1
        if t.fail_next_transaction:
            t.fail_next_transaction = False
            raise ClientError({"Error": {"Code": "TransactionCanceledException"},
                               "CancellationReasons": [{"Code": "ThrottlingError"}, {"Code": "None"}]},
                              "TransactWriteItems")
        puts = [op["Put"] for op in TransactItems]
        reasons, failed = [], False
        for put in puts:
            item = {k: _plain(v) for k, v in put["Item"].items()}
            clash = put.get("ConditionExpression") == "attribute_not_exists(sk)" and (item["pk"], item["sk"]) in t.items
            reasons.append({"Code": "ConditionalCheckFailed" if clash else "None"})
            failed = failed or clash
        if failed:  # all or nothing
            raise ClientError({"Error": {"Code": "TransactionCanceledException"}, "CancellationReasons": reasons},
                              "TransactWriteItems")
        for put in puts:
            item = {k: _plain(v) for k, v in put["Item"].items()}
            t.items[(item["pk"], item["sk"])] = item


def _holds(condition, names, values, current) -> bool:
    """The condition expressions DynamoStore uses, checked the way DynamoDB checks them."""
    if condition == "attribute_not_exists(sk)":
        return current is None
    assert names == {"#s": "status", "#a": "attempts"}, names
    current = current or {}
    same_status = current.get("status") == values[":s"]
    same_attempts = "attempts" in current and Decimal(current["attempts"]) == Decimal(values[":a"])
    if condition == "#s = :s AND #a = :a":
        return same_status and same_attempts
    assert condition == "#s = :s AND (attribute_not_exists(#a) OR #a = :a)", condition
    return same_status and ("attempts" not in current or same_attempts)


class FakeTable:
    """pk/sk table. Set fail_next_transaction to make the next transaction fail as throttled.

    Like the real table for a moment after a delete, a read that is not strongly consistent still
    finds the deleted record."""

    def __init__(self, name="test-inbox"):
        self.name = name
        self.items: dict[tuple[str, str], dict] = {}
        self.lagging: dict[tuple[str, str], dict] = {}  # deleted, but not yet for every read
        self.meta = types.SimpleNamespace(client=_Client(self))
        self.transactions = 0
        self.fail_next_transaction = False

    def _visible(self, consistent):
        return self.items if consistent else {**self.lagging, **self.items}

    def put_item(self, Item, ConditionExpression=None, ExpressionAttributeNames=None, ExpressionAttributeValues=None):
        key = (Item["pk"], Item["sk"])
        if ConditionExpression and not _holds(ConditionExpression, ExpressionAttributeNames,
                                              ExpressionAttributeValues, self.items.get(key)):
            raise ClientError({"Error": {"Code": "ConditionalCheckFailedException"}}, "PutItem")
        self.items[key] = dict(Item)
        return {}

    def get_item(self, Key, ConsistentRead=False):
        found = self._visible(ConsistentRead).get((Key["pk"], Key["sk"]))
        return {"Item": dict(found)} if found else {}

    def delete_item(self, Key):
        gone = self.items.pop((Key["pk"], Key["sk"]), None)
        if gone is not None:
            self.lagging[(Key["pk"], Key["sk"])] = gone
        return {}

    def query(self, KeyConditionExpression, Limit, ScanIndexForward=True, ConsistentRead=False):
        pk = next(v for a, op, v in KeyConditionExpression.parts if a == "pk")
        after = next((v for a, op, v in KeyConditionExpression.parts if a == "sk" and op == "gt"), None)
        rows = sorted((sk, it) for (p, sk), it in self._visible(ConsistentRead).items()
                      if p == pk and (after is None or sk > after))
        page = [dict(it) for _, it in rows[:Limit]]
        out = {"Items": page}
        if len(rows) > Limit:
            out["LastEvaluatedKey"] = {"pk": pk, "sk": page[-1]["sk"]}
        return out

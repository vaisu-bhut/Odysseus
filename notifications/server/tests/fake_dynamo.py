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


class FakeTable:
    """pk/sk table. Set fail_next_transaction to make the next transaction fail as throttled."""

    def __init__(self, name="test-inbox"):
        self.name = name
        self.items: dict[tuple[str, str], dict] = {}
        self.meta = types.SimpleNamespace(client=_Client(self))
        self.transactions = 0
        self.fail_next_transaction = False

    def put_item(self, Item, ConditionExpression=None):
        key = (Item["pk"], Item["sk"])
        if ConditionExpression == "attribute_not_exists(sk)" and key in self.items:
            raise ClientError({"Error": {"Code": "ConditionalCheckFailedException"}}, "PutItem")
        self.items[key] = dict(Item)
        return {}

    def get_item(self, Key, ConsistentRead=False):
        found = self.items.get((Key["pk"], Key["sk"]))
        return {"Item": dict(found)} if found else {}

    def delete_item(self, Key):
        self.items.pop((Key["pk"], Key["sk"]), None)
        return {}

    def query(self, KeyConditionExpression, Limit, ScanIndexForward=True):
        pk = next(v for a, op, v in KeyConditionExpression.parts if a == "pk")
        after = next((v for a, op, v in KeyConditionExpression.parts if a == "sk" and op == "gt"), None)
        rows = sorted((sk, it) for (p, sk), it in self.items.items() if p == pk and (after is None or sk > after))
        page = [dict(it) for _, it in rows[:Limit]]
        out = {"Items": page}
        if len(rows) > Limit:
            out["LastEvaluatedKey"] = {"pk": pk, "sk": page[-1]["sk"]}
        return out

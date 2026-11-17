"""AWS Lambda entry for the messages service.

Called two ways:
  - by the function URL (Slack's Events API posts to /slack/events)
  - by the schedule, with the input {"tick": true}: check Gmail and send waiting replies

Settings come from the environment (INBOX_URL, STATE_TABLE, SSM_PREFIX). Secrets come from
AWS Systems Manager Parameter Store under SSM_PREFIX, as encrypted values:
    inbox-token, slack-signing-secret, slack-user-token,
    gmail-client-id, gmail-client-secret, gmail-refresh-token
A platform whose secrets are missing is simply switched off.
"""

from __future__ import annotations

import os

from gmail import GmailApi
from inbox import InboxClient
from rules import load_rules
from service import Service
from slack import SlackApi


def make_service(inbox, state, rules: dict, secrets: dict, **kwargs) -> Service:
    slack_api = SlackApi(secrets["slack-user-token"]) if secrets.get("slack-user-token") else None
    gmail_api = None
    if secrets.get("gmail-client-id") and secrets.get("gmail-client-secret") and secrets.get("gmail-refresh-token"):
        gmail_api = GmailApi(secrets["gmail-client-id"], secrets["gmail-client-secret"], secrets["gmail-refresh-token"])
    return Service(inbox, state, rules, slack_api=slack_api, slack_secret=secrets.get("slack-signing-secret", ""),
                   gmail_api=gmail_api, **kwargs)


def _from_aws() -> Service:
    import boto3

    from state import DynamoState

    prefix = os.environ.get("SSM_PREFIX", "/calm-messages/").rstrip("/") + "/"
    ssm = boto3.client("ssm")
    secrets = {}
    for page in ssm.get_paginator("get_parameters_by_path").paginate(Path=prefix, WithDecryption=True):
        for p in page["Parameters"]:
            secrets[p["Name"][len(prefix):]] = p["Value"]
    return make_service(InboxClient(os.environ["INBOX_URL"], secrets.get("inbox-token", "")),
                        DynamoState(os.environ["STATE_TABLE"]), load_rules(), secrets)


_service: Service | None = None


def lambda_handler(event, context):  # noqa: ARG001 (AWS signature)
    global _service
    if _service is None:
        _service = _from_aws()
    if isinstance(event, dict) and event.get("tick"):
        return _service.tick()
    if isinstance(event, dict) and "requestContext" in event:
        return _service.handle_http(event)
    return {"ignored": True}

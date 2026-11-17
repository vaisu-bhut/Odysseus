"""AWS Lambda entry for the messages service.

Called two ways:
  - by the function URL (Slack's Events API posts to /slack/events)
  - by the schedule, with the input {"tick": true}: check Gmail and send waiting replies

Settings come from the environment (INBOX_URL, STATE_TABLE, SSM_PREFIX). Secrets come from
AWS Systems Manager Parameter Store under SSM_PREFIX, as encrypted values:
    inbox-token, slack-signing-secret, slack-user-token,
    gmail-client-id, gmail-client-secret,
    gmail-refresh-token               the main Gmail account
    gmail-refresh-token-<label>       each further Gmail account, e.g. gmail-refresh-token-work
A platform whose secrets are missing is simply switched off.
"""

from __future__ import annotations

import os

from gmail import ACCOUNT_RE, MAIN_ACCOUNT, GmailApi
from inbox import InboxClient
from rules import load_rules
from service import Service
from slack import SlackApi

REFRESH_TOKEN = "gmail-refresh-token"


def gmail_accounts(secrets: dict) -> dict:
    """{label: GmailApi} for every Gmail refresh token in the secrets; all share one OAuth client."""
    client_id, client_secret = secrets.get("gmail-client-id"), secrets.get("gmail-client-secret")
    if not (client_id and client_secret):
        return {}
    accounts = {}
    for name, token in secrets.items():
        if not token:
            continue
        if name == REFRESH_TOKEN:
            label = MAIN_ACCOUNT
        elif name.startswith(REFRESH_TOKEN + "-") and ACCOUNT_RE.match(name[len(REFRESH_TOKEN) + 1:]):
            label = name[len(REFRESH_TOKEN) + 1:]
        else:
            continue
        accounts[label] = GmailApi(client_id, client_secret, token)
    return dict(sorted(accounts.items(), key=lambda kv: (kv[0] != MAIN_ACCOUNT, kv[0])))


def make_service(inbox, state, rules: dict, secrets: dict, **kwargs) -> Service:
    slack_api = SlackApi(secrets["slack-user-token"]) if secrets.get("slack-user-token") else None
    return Service(inbox, state, rules, slack_api=slack_api, slack_secret=secrets.get("slack-signing-secret", ""),
                   gmail_accounts=gmail_accounts(secrets), **kwargs)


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
        # The tick stops in time and saves how far it got, rather than being cut off mid-way.
        return _service.tick(context.get_remaining_time_in_millis() if context else None)
    if isinstance(event, dict) and "requestContext" in event:
        return _service.handle_http(event)
    return {"ignored": True}

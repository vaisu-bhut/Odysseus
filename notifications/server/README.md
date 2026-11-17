# Inbox server

One AWS Lambda function (Python 3.13, arm64, 128 MB) behind a function URL, and one DynamoDB
table. Code in `src/`, AWS setup in `terraform/`, tests in `tests/`.

## API

Phone to PC:

| Request | Token scope | What it does |
|---|---|---|
| `GET /health` | none | `{"ok": true}` |
| `POST /messages` `{"id", "text", "createdAt"}` | send (phone) | Stores a note. Sending the same `id` again stores nothing new, so the phone can retry safely. |
| `GET /messages?after=<cursor>&limit=<1-100>` | read (PC) | Notes received after the cursor, oldest first, plus the next cursor. |
| `DELETE /messages/<key>` | manage (PC) | Dismisses one note. |

Gmail, Slack and others to the phone:

| Request | Token scope | What it does |
|---|---|---|
| `POST /deliver` `{"id", "platform", "chat", "sender", "text", "sentAt", "priority", "ref"}` | deliver (messages service) | Stores a message for the phone. `priority` is `now` or `later`; `ref` is what is needed to reply and never leaves the server. |
| `GET /incoming?after=&limit=` | inbox (phone) | Messages for the phone, oldest first, with `canReply`. |
| `POST /replies` `{"id", "messageKey", "text"}` | reply (phone) | A reply to one of those messages. |
| `GET /replies?after=&limit=` | reply (phone) | The phone's replies and whether each was sent. |
| `GET /replies/pending` | outbox (messages service) | Replies waiting to be sent, with their `ref`. |
| `POST /replies/<key>/result` `{"ok", "error", "retry"}` | outbox (messages service) | Sent, failed, or try again later (up to 5 tries). |

Every request except `/health` needs `Authorization: Bearer <token>`. Records are sorted by the
time the server received them, so a note written offline hours ago still shows up as new on the
PC. Every `id` is stored once, so retries never duplicate anything: a record and its "seen this
id" marker are written in one transaction, so a failure half-way never leaves an id that looks
stored. Replies waiting to be sent have their own small list, so they are found at once however
many old replies there are.

Limits: text up to 2,000 characters (any language, emoji included), body up to 16 KB, `ref` up
to 2 KB. Everything is kept 30 days.

## Test

```
python -m unittest discover -s tests -v
```

36 tests:
- **Notes:** tokens and scopes, sending, retries, cursors and paging, offline-queued notes, expiry,
  dismissing, bad input, no internal details in error replies.
- **Two-way:**
  - delivery and duplicates; the reply reference staying on the server; separate phone and PC
    inboxes; each token limited to its job;
  - the full reply round trip; retries then giving up; permanent failures; replies to messages that
    cannot be answered or have expired;
  - a waiting reply behind 1,050 old ones; old data files still loading.
- **The AWS storage code**, against an in-memory stand-in for DynamoDB (no AWS needed): stored
  once, nothing half-stored when a write fails, the reply round trip.

Local server (same code, data in `.local/inbox.json`, test tokens in `.local/dev-tokens.json`):

```
python local_server.py --host 127.0.0.1
```

## Deploy to AWS

You need the AWS CLI with your account signed in (`aws configure`) and Terraform. Neither is
on this PC yet:

```
winget install Amazon.AWSCLI
winget install Hashicorp.Terraform
```

Then:

```
python tools\new_tokens.py
cd terraform
terraform init
terraform apply
```

`new_tokens.py` prints the phone, desktop and messages tokens **once** and writes only their
hashes to `terraform/tokens.auto.tfvars`. `terraform apply` prints `inbox_url`: give it, with
the right token, to the phone, the PC and the messages service.

To get an email if the AWS bill ever passes $1 in a month, add `alert_email = "you@example.com"`
to a `terraform.tfvars` file before `apply`.

To change the tokens: run `new_tokens.py` again, `terraform apply`, and update every device.

## Cost

At 50 notes a day with the PC checking every 30 seconds around the clock, plus the phone checking
every 15 minutes and the messages service delivering mail and Slack messages: roughly 100,000
Lambda requests and a few thousand DynamoDB writes a month. Lambda's always-free allowance is
1 million requests; DynamoDB's is 25 GB plus 25 provisioned read and write units per account. The
table uses provisioned capacity (5 read, 5 write units; the messages service's table takes another
5 and 5) because on-demand tables are billed from the first request. Logs are kept 7 days.

## Files

```
src/handler.py        the API (also used by local_server.py)
src/store.py          DynamoDB storage, and a JSON-file store for local testing
tests/                unit tests
local_server.py       runs the API on this PC
tools/new_tokens.py   makes the three tokens
terraform/            the AWS setup
```

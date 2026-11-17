# Inbox server

One AWS Lambda function (Python 3.13, arm64, 128 MB) behind a function URL, and one DynamoDB
table. Code in `src/`, AWS setup in `terraform/`, tests in `tests/`.

## API

| Request | Token scope | What it does |
|---|---|---|
| `GET /health` | none | `{"ok": true}` |
| `POST /messages` `{"id", "text", "createdAt"}` | send (phone) | Stores a message. Sending the same `id` again stores nothing new, so the phone can retry safely. |
| `GET /messages?after=<cursor>&limit=<1-100>` | read (PC) | Messages received after the cursor, oldest first, plus the next cursor. |
| `DELETE /messages/<key>` | manage (PC) | Dismisses one message. |

Every request except `/health` needs `Authorization: Bearer <token>`. Messages are sorted by
the time the server received them, so one written offline hours ago still shows up as new on
the PC.

Limits: text up to 2,000 characters, body up to 8 KB. Messages are kept 30 days.

## Test

```
python -m unittest discover -s tests -v
```

17 tests: tokens and scopes, sending, retries, cursors and paging, offline-queued messages,
expiry, dismissing, bad input, and no internal details in error replies.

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

`new_tokens.py` prints the phone token and the desktop token **once** and writes only their
hashes to `terraform/tokens.auto.tfvars`. `terraform apply` prints `inbox_url`: give it, with
the right token, to the phone and the PC.

To get an email if the AWS bill ever passes $1 in a month, add `alert_email = "you@example.com"`
to a `terraform.tfvars` file before `apply`.

To change the tokens: run `new_tokens.py` again, `terraform apply`, and update both devices.

## Cost

At 50 messages a day with the PC checking every 30 seconds around the clock: about 90,000 Lambda
requests and a few thousand DynamoDB writes a month. Lambda's always-free allowance is 1 million
requests; DynamoDB's is 25 GB plus 25 provisioned read and write units. The table uses
provisioned capacity (1 read, 1 write unit) because on-demand tables are billed from the first
request. Logs are kept 7 days.

## Files

```
src/handler.py        the API (also used by local_server.py)
src/store.py          DynamoDB storage, and a JSON-file store for local testing
tests/                unit tests
local_server.py       runs the API on this PC
tools/new_tokens.py   makes the two tokens
terraform/            the AWS setup
```

# Notes service

One AWS Lambda function (Python 3.13, arm64, 128 MB) behind a function URL, one DynamoDB table
with a change index, and one private S3 bucket for voice recordings. Code in `src/`, AWS setup in
`terraform/`, tests in `tests/`.

## API

| Request | Token scope | What it does |
|---|---|---|
| `GET /health` | none | `{"ok": true}` |
| `PUT /notes/<id>` `{"kind", "text", "createdAt", "updatedAt", "version", "deleted", "audio"}` | write (phone) | Stores the note if `version` is newer than the one stored. A repeat or an older version changes nothing. |
| `POST /notes/<id>/audio` `{"type": "audio/mp4", "size"}` | write | A link to upload that note's recording straight to storage (15 minutes). It is signed for exactly `size` bytes: an upload of any other length is refused (403). |
| `GET /notes?after=<cursor>&limit=<1-200>` | read (PC; the phone to restore) | Notes changed after the cursor, in the order they changed, with tombstones for deleted ones. `after` can also be a time (13-digit ms). |
| `GET /notes/<id>/audio` | read | A link to play that note's recording (10 minutes). |

`kind` is `text` or `voice`. A voice note's `audio` is `{"durationMs"}`; its recording must have
been uploaded first (otherwise 409, and the phone uploads it and tries again). Every request
except `/health` needs `Authorization: Bearer <token>`.

Limits:
- **Notes:** text up to 20,000 characters (any language, emoji included); body up to 128 KB.
- **Recordings:** up to 25 MB and an hour.
- **Deleted notes:** remembered for 90 days so every PC hears about them. Live notes never expire.
  Whenever a note is a tombstone after a request (a new delete, a repeat of it, or a late old
  version), its recording is deleted. So a recording that finished uploading after its note was
  deleted goes as soon as the phone sends the tombstone again.

## Test

```
python -m unittest discover -s tests -v
```

41 tests:
- tokens and scopes; writing, reading, the change feed and its cursor (an edit moves a note to the
  end, so the PC sees it);
- newer version wins, repeats and late old versions change nothing;
- bad input; long text in any language;
- voice notes: upload link, note before its recording, signed and expiring links for one exact
  size, size limits, caption edits;
- deletes, tombstones and their expiry, recordings deleted with their note (also one that arrives
  after the delete, and when the write's reply was lost), no undelete by a late old version.

All of that runs twice: on the file storage used locally, and on the AWS storage code against an
in-memory stand-in for DynamoDB. Also: the S3 code against a stand-in for S3 (links signed for
the declared size), and the local server over real HTTP (wrong lengths and cut-off uploads are
refused).

Local server (same code; notes in `.local/notes.json`, recordings in `.local/audio-store/`, test
tokens in `.local/dev-tokens.json`):

```
python local_server.py
```

The emulator reaches it at `http://10.0.2.2:8790`, the PC at `http://127.0.0.1:8790`. Upload and
playback links point at `/blob/...` on the same server, signed and short-lived like S3's.

## Deploy to AWS

You need the AWS CLI signed in (`aws configure`) and Terraform:

```
python tools\new_tokens.py
cd terraform
terraform init
terraform apply
```

`new_tokens.py` prints the phone and desktop tokens **once** and writes only their hashes to
`terraform/tokens.auto.tfvars`. `terraform apply` prints `notes_url`: give it, with the right
token, to the phone and to Calm Inbox.

Before `apply`, put `alert_email = "you@example.com"` (your own address) in
`terraform/terraform.tfvars`; it is required. It gets the request-flood alarm: more than 600
requests in an hour (normal use is about 60). After the first `apply`, AWS emails a subscription
confirmation for it: click it once.

## Files

```
src/handler.py        the API (also used by local_server.py)
src/store.py          DynamoDB storage, and a JSON-file store for local testing
src/blobs.py          recordings: S3 with signed links, or a local folder
tests/                unit tests (fake_dynamo.py and fake_s3.py: in-memory DynamoDB and S3 stand-ins)
local_server.py       runs the API and the recording links on this PC
tools/new_tokens.py   makes the two tokens
terraform/            the AWS setup: table and index, bucket, function, URL, flood alarm
```

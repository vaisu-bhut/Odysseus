# Notes: text and voice notes from the calm phone

Write a note or record one on the phone. It is kept on the phone first, then copied to your own
notes service in AWS, and Calm Inbox on the PC shows it in its Notes tab. Notes are edited on the
phone only; the PC reads them, plays the recordings, and can keep each note as a file in a folder
you choose.

```
 Phone: Notes app                       AWS (yours)                         PC: Calm Inbox
 write / record / edit / delete  --->   notes service  ------------------> Notes tab: read,
 (on the phone first; synced            (Lambda + DynamoDB),               search, copy, play
  when there is signal)                 recordings in a private bucket     optional: .md/.m4a files
                                                                           in a folder you pick
```

- **phone\\**: the Android app `com.rajadi.lockdown.notes`. Keeper's policy already lists it as one
  of the two apps allowed online, with the microphone.
- **server\\**: the notes service: one Lambda function, one DynamoDB table, one private S3 bucket
  for recordings. Also runs on the PC as a local test server.
- The PC side is the Notes tab of Calm Inbox, in [../notifications/windows](../notifications/windows/README.md).

## How it behaves

- **Nothing is lost.** Every note is saved on the phone first. Without signal it waits, and syncs
  when there is signal, including after a restart.
- **The phone decides.** Each change gets a new version number; the service keeps the highest, so
  a retry or a late arrival can never undo an edit.
- **Voice notes** are recorded on the phone (AAC in .m4a, about 0.5 MB a minute, up to 10 minutes),
  with an optional caption. They play on the phone without internet. On the PC they play through
  a link that works for 10 minutes.
- **Deleting** removes the note from the phone at once, and from the service, the PC and the
  folder at the next sync. The service forgets a deleted note entirely after 90 days.
- **A new or reset phone:** Settings > Restore notes brings every note and recording back.

## Security

- Two tokens, each limited to its job: the phone's writes and reads its notes; the PC's only reads.
  AWS stores only their SHA-256 hashes.
- Recordings are in a private, encrypted S3 bucket that blocks public access. The phone gets a link
  to upload one file for 15 minutes; the PC gets a link to play one file for 10 minutes.
- Everything is HTTPS. The phone's release build refuses plain HTTP.
- No AI and no transcription: recordings stay recordings.

## Cost

At personal volume: free (Lambda and DynamoDB free tiers), plus S3 storage after the first year at
about $0.02 per GB a month. A year of voice notes at 10 short notes a day is about 1 GB.

## Setup order

1. Deploy the service: [server/README.md](server/README.md). You get the notes address and two tokens.
2. Phone: install the app, send it the address and phone token: [phone/README.md](phone/README.md).
3. PC: give Calm Inbox the address and notes desktop token, and optionally a folder:
   [../notifications/windows/README.md](../notifications/windows/README.md).

## Try it on this PC first (no AWS)

```
python server\local_server.py
powershell -ExecutionPolicy Bypass -File phone\tools\set-notes.ps1 -Url http://10.0.2.2:8790 -Token <phone token from server\.local\dev-tokens.json>
powershell -ExecutionPolicy Bypass -File ..\notifications\windows\tools\set-notes.ps1 -Url http://127.0.0.1:8790 -Token <desktop token>
```

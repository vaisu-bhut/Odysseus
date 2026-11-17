# Notifications: the inbox and the apps around it

One small inbox in AWS, used in two directions:

```
 Phone: Notifications app                AWS inbox                      PC: Calm Inbox
 "To your PC" notes  ------------------> notes  ----------------------> checks every 30 s,
 (written on the phone first,             (keeps 30 days)               Windows notification
  sent when there is signal)

 "Inbox" tab  <------------------------- messages <-------------------- messages service
 checks every 15 min; right-away ones      for the phone                 (Gmail and Slack,
 notify, the rest wait for 12:00 / 18:00                                 ../../messages)
 replies  ------------------------------> replies ---------------------> sent on Slack / Gmail
```

- **server\\**: one Lambda function with a function URL and one DynamoDB table. At personal volume
  it stays inside AWS's always-free allowances (Lambda 1 million requests a month, DynamoDB 25 GB
  and 25 provisioned units). Also runs on the PC as a local test server.
- **phone\\**: the Android app `com.rajadi.lockdown.notify`. Keeper's policy lets it, and only it
  besides Notes, reach the internet.
- **windows\\**: Calm Inbox, a Tauri tray app. Starts with Windows, sits above the taskbar in the
  bottom-right corner, hides to the tray. Its Notes tab shows the phone's notes
  ([../notes](../notes/README.md)).
- **../../messages**: the Gmail and Slack connectors that fill the phone's inbox and send replies.

## Security

- Three tokens, each limited to its job. The phone's can send notes, read its own inbox and reply.
  The PC's can only read and dismiss notes. The messages service's can only deliver messages and
  collect replies. A lost phone cannot read the PC's notes; the PC cannot see the phone's mail.
- AWS stores only SHA-256 hashes of the tokens. The tokens themselves exist on the devices.
- What is needed to reply on Slack or Gmail (channel, thread, address) stays on the server; the
  phone only sees the message text.
- Everything deletes itself after 30 days (DynamoDB TTL).
- Everything is HTTPS. The phone's release build refuses plain HTTP; the debug build also allows
  the local test server.

## Setup order

1. Deploy the inbox: [server/README.md](server/README.md). You get the inbox address and three tokens.
2. Phone: install the app, then send it the address and phone token over USB:
   [phone/README.md](phone/README.md).
3. PC: install Calm Inbox and give it the address and desktop token:
   [windows/README.md](windows/README.md).
4. Gmail and Slack: [../messages/README.md](../messages/README.md).

## Try it all on this PC first (no AWS)

```
python server\local_server.py --host 127.0.0.1
python ..\messages\local_server.py --fake
```

Test tokens are in `server\.local\dev-tokens.json`. Point the emulator's app at
`http://10.0.2.2:8787`, Calm Inbox at `http://127.0.0.1:8787`, and send test Slack and Gmail
messages with `..\messages\tools\simulate.py`.

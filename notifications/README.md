# Notifications: phone to PC

Write something on the phone, and it shows up in a small window in the bottom-right corner of
your PC.

```
 Phone: Notifications app          AWS                         PC: Calm Inbox
 writes the message on the   -->   Lambda function URL   <--   checks every 30 s,
 phone first, sends when           + DynamoDB table             shows new messages,
 there is signal                   (keeps 30 days)              Windows notification
```

- **server\\**: one Lambda function with a function URL and one DynamoDB table. At personal volume
  it stays inside AWS's always-free allowances (Lambda 1 million requests a month, DynamoDB 25 GB
  and 25 provisioned units). Also runs on the PC as a local test server.
- **phone\\**: the Android app `com.rajadi.lockdown.notify`. Keeper's policy lets it, and only it
  besides Notes, reach the internet.
- **windows\\**: Calm Inbox, a Tauri tray app. Starts with Windows, sits above the taskbar in the
  bottom-right corner, hides to the tray.

## Security

- Two tokens: the phone's can only **send**; the PC's can only **read and dismiss**. A lost phone
  cannot read your inbox, and the PC cannot post as the phone.
- AWS stores only SHA-256 hashes of the tokens. The tokens themselves exist on the two devices.
- Messages delete themselves after 30 days (DynamoDB TTL).
- Everything is HTTPS. The phone's release build refuses plain HTTP; the debug build also allows
  the local test server.

## Setup order

1. Deploy the inbox: [server/README.md](server/README.md). You get the inbox address and two tokens.
2. Phone: install the app, then send it the address and phone token over USB:
   [phone/README.md](phone/README.md).
3. PC: install Calm Inbox and give it the address and desktop token:
   [windows/README.md](windows/README.md).

## Try it all on this PC first (no AWS)

```
python server\local_server.py --host 127.0.0.1
```

It prints where the two test tokens are (`server\.local\dev-tokens.json`). Then point the
emulator's app at `http://10.0.2.2:8787` and Calm Inbox at `http://127.0.0.1:8787`.

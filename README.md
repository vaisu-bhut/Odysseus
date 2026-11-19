# Lockdown app

Everything for the calm phone lives here. Each part has its own folder and builds and runs on
its own.

```
lockdown-app\
  keeper\                 Keeper, the main app: locks the phone down (Android device owner)
  notifications\          the inbox and the apps around it
    server\               the inbox in AWS (Lambda + DynamoDB), plus a local test server
    phone\                the phone's Notifications app (one of the two apps allowed online)
    windows\              Calm Inbox, the tray widget in the bottom-right corner of the PC
  messages\               Gmail and Slack to the phone, replies back (Lambda + schedule)
  notes\                  text and voice notes
    server\               the notes service in AWS (Lambda + DynamoDB + private S3), plus a local test server
    phone\                the phone's Notes app (the other app allowed online)
  docs\                   plans
```

Later apps get their own folder next to `notifications\`, `messages\` and `notes\`. Calm Inbox
(`notifications\windows`) shows both messages and notes on the PC.

| Part | Built with | Start here |
|---|---|---|
| Keeper | Kotlin, Jetpack Compose | [keeper/README.md](keeper/README.md) |
| Inbox server | Python on AWS Lambda, DynamoDB, Terraform | [notifications/server/README.md](notifications/server/README.md) |
| Phone app | Kotlin, Jetpack Compose, WorkManager | [notifications/phone/README.md](notifications/phone/README.md) |
| Windows widget | Tauri 2 (Rust + plain HTML/JS) | [notifications/windows/README.md](notifications/windows/README.md) |
| Messages service | Python on AWS Lambda, EventBridge Scheduler, Terraform | [messages/README.md](messages/README.md) |
| Notes service | Python on AWS Lambda, DynamoDB, S3, Terraform | [notes/server/README.md](notes/server/README.md) |
| Notes app | Kotlin, Jetpack Compose, WorkManager | [notes/phone/README.md](notes/phone/README.md) |

How they fit together: [notifications/README.md](notifications/README.md).

Gmail (one or several accounts) and Slack are built. Still planned: Teams, Telegram and WhatsApp.
See [docs/messages-from-everywhere.md](docs/messages-from-everywhere.md).

Before locking the real phone, read [docs/s23-fe-risks-and-security.md](docs/s23-fe-risks-and-security.md):
what can break, how to undo it, every way into the phone, and keeping calls and texts working.

What AWS costs for all of it: [docs/aws-cost.md](docs/aws-cost.md) ($0 a month, plus a few cents
for voice recordings after the first year).

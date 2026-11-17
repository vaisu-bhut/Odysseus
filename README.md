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
  docs\                   plans
```

Later apps (for example Notes) get their own folder next to `notifications\` and `messages\`.

| Part | Built with | Start here |
|---|---|---|
| Keeper | Kotlin, Jetpack Compose | [keeper/README.md](keeper/README.md) |
| Inbox server | Python on AWS Lambda, DynamoDB, Terraform | [notifications/server/README.md](notifications/server/README.md) |
| Phone app | Kotlin, Jetpack Compose, WorkManager | [notifications/phone/README.md](notifications/phone/README.md) |
| Windows widget | Tauri 2 (Rust + plain HTML/JS) | [notifications/windows/README.md](notifications/windows/README.md) |
| Messages service | Python on AWS Lambda, EventBridge Scheduler, Terraform | [messages/README.md](messages/README.md) |

How they fit together: [notifications/README.md](notifications/README.md).

Gmail (one or several accounts) and Slack are built. Still planned: Teams, Telegram and WhatsApp.
See [docs/messages-from-everywhere.md](docs/messages-from-everywhere.md).

Before locking the real phone, read [docs/s23-fe-risks-and-security.md](docs/s23-fe-risks-and-security.md):
what can break, how to undo it, and every way into the phone.

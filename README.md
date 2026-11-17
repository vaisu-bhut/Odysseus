# Lockdown app

Everything for the calm phone lives here. Each part has its own folder and builds and runs on
its own.

```
lockdown-app\
  keeper\                 Keeper, the main app: locks the phone down (Android device owner)
  notifications\          phone -> cloud -> PC messages
    server\               the inbox in AWS (Lambda + DynamoDB), plus a local test server
    phone\                the phone's Notifications app (one of the two apps allowed online)
    windows\              Calm Inbox, the tray widget in the bottom-right corner of the PC
```

Later apps (for example Notes) get their own folder next to `notifications\`.

| Part | Built with | Start here |
|---|---|---|
| Keeper | Kotlin, Jetpack Compose | [keeper/README.md](keeper/README.md) |
| Inbox server | Python on AWS Lambda, DynamoDB, Terraform | [notifications/server/README.md](notifications/server/README.md) |
| Phone app | Kotlin, Jetpack Compose, WorkManager | [notifications/phone/README.md](notifications/phone/README.md) |
| Windows widget | Tauri 2 (Rust + plain HTML/JS) | [notifications/windows/README.md](notifications/windows/README.md) |

How they fit together: [notifications/README.md](notifications/README.md).

Next up, planned and not built: messages from Gmail, Slack, Teams, Telegram and WhatsApp to the
phone, with replies. See [docs/messages-from-everywhere.md](docs/messages-from-everywhere.md).

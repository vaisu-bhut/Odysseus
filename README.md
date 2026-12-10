# Odysseus

One app: Odysseus, which takes charge of an Android phone (Android device owner) and keeps the time
sinks out. Play Store stays open, but feed and short-video apps, games and every browser except
Brave can never be on the phone, Samsung's own apps are hidden, and apps get short internet breaks,
never during a call. Everything else, uninstalling any app included, works as on any phone.

Odysseus cannot be uninstalled. The only way out is the reset PIN, which erases the phone.

```
odysseus\     the app (Kotlin, Jetpack Compose): start with odysseus\README.md
docs\         before locking the real phone: what can break, how to get out, what can get in
```

- Build, set up, test: [odysseus/README.md](odysseus/README.md)
- Before locking the real phone: [docs/s23-fe-risks-and-security.md](docs/s23-fe-risks-and-security.md)

Notes, mail and messages use ordinary apps from Play Store (Google Keep, Gmail, Slack, Teams).

## Download

The newest build, published on every push to `main`:
https://github.com/vaisu-bhut/Odysseus/releases/latest/download/odysseus.apk

Installing it is part of setting up a phone (odysseus/README.md, Set up a phone).

## Requirements

- Android 13 or newer, any brand, phone or tablet, with Google Play.
- A PC with adb, once, to make Odysseus the device owner (README, Set up a phone).
- No accounts on the phone during that step: sign out or factory reset first. A phone already
  managed by a company or school cannot take Odysseus.

## License

MIT: anyone may use, change and share it. See [LICENSE](LICENSE).

# Messages from everywhere: plan

Goal: important messages from Gmail, Slack, Teams, Telegram and WhatsApp reach the calm phone
as one short line each, you can reply from the phone, and everything else waits for a digest.
It reuses the inbox in `notifications\server`, in the other direction.

Status (16 Nov 2026): **Gmail and Slack are built** in [`messages\`](../messages/README.md), with
the filter, the phone inbox, the 12:00 / 18:00 digest and replies. Gmail takes several accounts;
Slack follows threads the way Slack does and sends `@here` to the digest; nothing is lost while
the inbox is down. Tested end to end on the Android 16 emulator with stand-in Slack and Gmail; not
yet run against real accounts or AWS.
One change from this plan: Gmail is checked every 2 minutes instead of using Google's push
(Pub/Sub), which removes the Google Cloud Pub/Sub setup and the weekly watch renewal.
Still to build: Teams, then the always-on box for Telegram and WhatsApp.

## Shape

```
 Gmail, Slack, Teams          Telegram, WhatsApp
 (official push to us)        (need a client that stays connected)
        |                              |
   Lambda connectors              small always-on box
        \______________   ____________/
                       \ /
                 one message format
                       |
              filter: now / later / drop
                       |
          inbox (to-phone side)  <-- replies go back the same way
                       |
     phone Notifications app: checks every 15 min and when opened
```

Every connector turns a message into the same shape: platform, chat, sender, text, time, and
a reference for replying. The filter and the phone never need to know which platform it came from.

## What each platform allows

| Platform | How | Runs on | Reply from phone | Catch |
|---|---|---|---|---|
| Gmail | Gmail API pushes "new mail" to Google Pub/Sub, which calls a Lambda. The watch is renewed weekly by a schedule. | serverless | yes | Needs a Google Cloud project and an OAuth screen. Left in "Testing" mode, Google expires the sign-in every 7 days, so the app has to be set to "In production" (unverified is fine for your own account). |
| Slack | A Slack app with your user token; Slack's Events API calls a Lambda. | serverless | yes, as you | Installing an app may need your workspace admin. |
| Teams (work) | Microsoft Graph change notifications for your chats call a Lambda; renewed every few days. | serverless | yes | Most work accounts need the org admin's approval. Check this first. |
| Telegram | TDLib, Telegram's own client library, signed in as you. | always-on box | yes | None big; it is Telegram's official way. |
| WhatsApp | An unofficial "linked device" client (whatsmeow), like WhatsApp Web. | always-on box | yes | Not official: small risk of a ban. WhatsApp signs out linked devices if the main phone is offline 14 days, so the main WhatsApp must stay on a phone that goes online (an old phone at home on Wi-Fi). |
| SMS | Already on the phone. | none | yes | none |

## Where the always-on part runs

Only Telegram and WhatsApp need it.

- A small box at home: a Raspberry Pi, or the PC (only while it is on). Power is the only cost.
- A small cloud machine: a few dollars a month (for example AWS Lightsail), or a free-tier VM
  from a provider that offers one (check the terms).

Either way it only makes outgoing connections, so nothing at home is opened to the internet.

## The calm part: the filter

Rules first, AI optional.

- **Now:** people on your list, direct messages that mention you, words like "urgent" or "today".
- **Later:** other direct messages, in a digest at times you pick (for example 12:00 and 18:00).
- **Drop:** group chatter, newsletters, promotions (Gmail's own categories help), bots.
- **Optional AI check:** a small model labels each message "needs you today / can wait / ignore"
  and writes the one-line summary. A few cents a month at personal volume. If it fails, the rules
  still decide.

## Getting to the phone

- The Notifications app checks the inbox every 15 minutes (Android's minimum for background work)
  and whenever it is opened. Free, and kind to the battery.
- For true emergencies the people who matter can still call or text, which always rings. An
  instant text for list members (through an SMS provider) can be added later; it costs a little
  per message and needs US carrier registration.

## Replies

Open a message on the phone, type a short reply, and it goes back through the inbox to the
connector that sends it on that platform. Text only.

## Security

- Platform sign-ins are kept in AWS Systems Manager Parameter Store as encrypted values (the
  standard tier is free; AWS Secrets Manager charges per secret).
- New token scopes: the phone gets "read messages for me" and "reply"; the connectors get "deliver".
- Each connector can only reach its own platform and the inbox.

## Cost

| Part | Cost |
|---|---|
| Gmail, Slack, Teams connectors (Lambda, Pub/Sub, schedules) | free tier |
| Always-on box for Telegram and WhatsApp | $0 at home, or a few dollars a month in the cloud |
| Optional AI filter | a few cents a month |
| Optional instant texts | per message |

## Build order

1. Inbox: add the to-phone direction and replies; give the phone app an inbox screen.
2. Gmail connector.
3. Slack connector.
4. Filter rules and digest times; optional AI check.
5. Teams, if your admin allows it.
6. The always-on box: Telegram first, then WhatsApp.

## Decisions for you

- Which platforms matter most, in order.
- Where the always-on box should run, if Telegram or WhatsApp are on the list.
- Whether list members should get an instant text, or the 15-minute check is enough.

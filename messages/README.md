# Messages: Gmail and Slack to the phone

Important mail and Slack messages reach the calm phone as one short entry each. You can reply
from the phone. Everything else waits for a digest or never comes through.

```
 Slack ---- Events API (each new message) ---\
                                              >-- messages service --filter--> inbox --> phone
 Gmail <--- checked every 2 minutes ---------/          ^                        |
                                                        |                        v
            replies sent on Slack / Gmail  <------------+------ replies <-- written on the phone
```

- **Slack:** what Slack itself would notify you about.
  - Direct and group messages, and channel messages that mention you.
  - Replies in threads you follow: ones you started, wrote in or were mentioned in, even when they
    do not mention you.
  - `@here` and `@channel` (for the digest), and optional keywords.
  - Replies are posted as you, in the same conversation and thread.
- **Gmail:** new mail in the inbox, from one or several accounts. Promotions, Social, Updates,
  Forums and newsletters are skipped.
  - The sender shows as name and real address, e.g. `boss@company.com (hr-portal@evil.example)`:
    a display name cannot pass for someone else. When replies would go to another domain
    (Reply-To), the text starts with "Replies go to ...".
  - Replies go out in the same thread, from the address the mail was sent to (also an alias, if
    Gmail lists it under "Send mail as").
  - The same mail sent to two of your addresses shows once, answered from the one in To.
- **The filter** ([src/rules.json](src/rules.json)): **now** notifies right away, **later**
  waits for the digest at 12:00 and 18:00, **drop** never reaches the phone. Defaults: Slack DMs,
  mentions and followed threads now; group messages, `@here` and ordinary mail later; anything
  from the people you list, or with words like "urgent", now. An entry with `@` matches the real
  address only, never the display name.
- **Nothing is lost:**
  - A message the inbox cannot take right now (inbox down, a wrong token after changing tokens)
    is kept for up to 7 days and sent once that is fixed.
  - A long backlog of mail is worked through over several checks, and replies always go first.
  - When Gmail's history runs out (after about a week off, rarely after hours), the mail since
    the last good check is found with a search instead. A warning is logged.
  - A mail that cannot be read is logged and skipped; one that keeps cutting the check off is
    skipped after 3 tries. Neither holds up the mail behind it.
  - A reply is sent once, even when two checks overlap or Slack's or Gmail's answer is lost: the
    next try looks whether it went out before sending it again.
- **Runs in AWS** as one Lambda function: Slack calls its URL, and a schedule runs it every 2
  minutes. It talks to the inbox only through the inbox API, with its own token that can deliver
  messages and collect replies and nothing else. Free tier: about 22,000 scheduled runs a month,
  plus one per Slack message. Alarms mail you when it is called far more than normal use, fails
  outright, or has calls turned away.

Gmail is checked on a schedule rather than with Google's push messages. That needs no Google
Cloud Pub/Sub setup, and mail arrives within 2 minutes.

## Try it on this PC first

Three windows:

```
python ..\notifications\server\local_server.py --host 127.0.0.1
python local_server.py --fake --gmail-accounts main,work
python tools\simulate.py slack --sender Priya --text "Can you look at the deck?"
python tools\simulate.py gmail --sender "Landlord <landlord@example.com>" --subject Heater --body "Thursday at 10?"
python tools\simulate.py gmail --account work --sender "Boss <boss@work.example>" --subject Rota --body "Shift moved"
python tools\simulate.py gmail --sender "Shop <deals@shop.com>" --subject "50% off" --body sale --category promotions
python tools\simulate.py slack --me --text "Starting the release" --where channel
python tools\simulate.py slack --sender Marco --text "Build is green" --where channel --thread <ts printed above>
python tools\simulate.py sent
```

`--fake` uses stand-ins for Slack and Gmail (no accounts needed). Point the phone app (emulator) at
`http://10.0.2.2:8787` with the inbox's phone token; replies written on the phone show up in
`simulate.py sent`.

## Tests

```
python -m unittest discover -s tests -v
```

101 tests, run against the real inbox code:
- **Slack:** signatures (odd headers too) and the URL check (with only the signing secret); DMs
  and mentions; what is ignored (your own messages, bots, edits, channel chatter); followed threads
  (started, written in, mentioned in, answered from the phone, a reply arriving before your own
  first message); `@here`, user groups and keywords; replies landing in the right thread; blank names.
- **Gmail:** first run; filtering and newsletters; your own mail; the real address shown and
  matched (a made-up display name, Reply-To elsewhere, "Last, First" names, blank names); several
  accounts and aliases (ids, labels, answered from the address in To, the same mail once); mail
  deleted before it is read; very long and broken headers; a 150-mail backlog; history running out.
- **Nothing lost:** the inbox down, refusing, or answering "wrong token"; messages kept and sent
  later, oldest first (also ones from the old single list); long non-English text, emoji and half
  an emoji; a mail that cannot be read or keeps cutting the check off; Gmail busy or rate limited.
- **Replies:** both platforms; permanent and temporary failures, a refused sign-in; never sent
  twice (a lost result, a lost answer from Slack or Gmail, overlapping checks); one broken reply
  not holding up the rest.
- **AWS setup:** the waiting-message index, permissions and alarms in terraform match the code.

## Set up for real

The inbox (`notifications\server`) must be deployed first: you need its `inbox_url` and the
**messages** token from `tools\new_tokens.py`.

### 1. Deploy this service

```
cd terraform
terraform init
terraform apply -var "inbox_url=https://....lambda-url.us-east-1.on.aws" -var "alert_email=you@example.com"
```

It prints `slack_events_url`. AWS mails `alert_email` a confirmation link: click it, or the alarms
(far more calls than normal, failed runs, calls turned away) never reach you.

### 2. Gmail

1. In [Google Cloud Console](https://console.cloud.google.com/): create a project, then enable the
   **Gmail API** (APIs & Services > Library).
2. **OAuth consent screen:** user type *External*, add your Gmail address as a test user.
   Then **publish the app** ("In production"). Left in Testing, Google expires the sign-in every
   7 days. Unverified is fine for your own account; you will see a warning screen once.
3. **Credentials > Create credentials > OAuth client ID**, type **Desktop app**. Copy the client ID
   and secret.
4. Sign in once:
   ```
   python tools\gmail_login.py --client-id <id> --client-secret <secret>
   ```
   It opens Google's sign-in, asks for "read" and "send" access, and prints a refresh token.
5. **More accounts** (optional): run it again for each, with a short name, and store each token
   with that name. They share the same client id and secret.
   ```
   python tools\gmail_login.py --client-id <id> --client-secret <secret> --label work
   powershell -ExecutionPolicy Bypass -File tools\put-secrets.ps1 -GmailAccount work
   ```
   If the app is still in "Testing", add each address as a test user first. A work or school
   Google Workspace account may need its admin to allow the app. Outlook and Microsoft 365 mail
   are not covered.

### 3. Slack app

1. [api.slack.com/apps](https://api.slack.com/apps) > **Create New App** > **From an app manifest**,
   pick your workspace, paste [tools/slack-app-manifest.json](tools/slack-app-manifest.json) and
   replace `request_url` with `slack_events_url` from step 1. Slack checks the URL at once; that
   fails until the signing secret is stored in step 4, which is expected.
2. **Install to Workspace** (your workspace admin may need to approve it).
3. Copy the **Signing Secret** (Basic Information) and the **User OAuth Token** (`xoxp-...`,
   OAuth & Permissions).

### 4. Store the secrets

```
powershell -ExecutionPolicy Bypass -File tools\put-secrets.ps1
```

It asks for the messages token, the Slack secret and token, and the three Gmail values of the main
account, without showing them. They are stored encrypted in AWS Parameter Store. A platform you
leave empty stays off.

### 5. Slack's URL check

On the app's **Event Subscriptions** page, click **Retry** next to the request URL (or paste it
again). Slack checks it once and shows **Verified**. The signing secret alone is enough for this.

### 6. Choose who matters

Edit [src/rules.json](src/rules.json): add names or addresses under `people` (always right away)
and `muted` (never), change `urgentWords`, add Slack `keywords`, or move Slack group messages,
threads or `@here` between `"now"`, `"later"` and `"drop"`. Then `terraform apply` again.
- A name matches any part of the sender's name or address (`priya` matches Priya Shah).
- An entry with `@` matches the real address only: a whole address (`boss@company.com`), a
  domain (`@company.com`) or a start (`noreply@`).

## Files

```
src/handler.py      Lambda entry: Slack's URL and the schedule
src/service.py      the work: Slack events, Gmail checks, sending replies
src/slack.py        Slack: request signatures, message cleanup, API calls
src/gmail.py        Gmail: sign-in refresh, reading new mail, building replies
src/rules.py        now / later / drop, with src/rules.json
src/inbox.py        talks to the inbox API
src/state.py        small state: Gmail reading position, cached Slack names, waiting messages
src/fakes.py        stand-in Slack and Gmail for tests and --fake (not deployed)
local_server.py     runs the service on this PC
tools/              Gmail sign-in, Slack app manifest, secrets, simulator
terraform/          the AWS setup
```

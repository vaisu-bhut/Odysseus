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
  Forums and newsletters are skipped. Replies go out in the same thread, from the address the mail
  came to. The same mail sent to two of your addresses shows once.
- **The filter** ([src/rules.json](src/rules.json)): **now** notifies right away, **later**
  waits for the digest at 12:00 and 18:00, **drop** never reaches the phone. Defaults: Slack DMs,
  mentions and followed threads now; group messages, `@here` and ordinary mail later; anything
  from the people you list, or with words like "urgent", now.
- **Nothing is lost:**
  - A message the inbox cannot take right now (inbox down, a wrong token after changing tokens)
    is kept for up to 7 days and sent once that is fixed.
  - A long backlog of mail is worked through over several checks, and replies always go first.
  - A reply is sent once, even when two checks overlap.
- **Runs in AWS** as one Lambda function: Slack calls its URL, and a schedule runs it every 2
  minutes. It talks to the inbox only through the inbox API, with its own token that can deliver
  messages and collect replies and nothing else. Free tier: about 22,000 scheduled runs a month,
  plus one per Slack message.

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

59 tests, run against the real inbox code:
- **Slack:** signatures and the URL check; DMs and mentions; what is ignored (your own messages,
  bots, edits, channel chatter); followed threads (started, written in, mentioned in, answered from
  the phone); `@here`, user groups and keywords; replies landing in the right thread.
- **Gmail:** first run; filtering and newsletters; your own mail; several accounts (ids, labels,
  replies from the right address, the same mail once); mail deleted before it is read; very long
  header chains; a 150-mail backlog spread over several checks.
- **Nothing lost:** the inbox down, refusing, or answering "wrong token"; messages kept and sent
  later, oldest first; long non-English text and emoji.
- **Replies:** both platforms; permanent and temporary failures; never sent twice (a lost result,
  overlapping checks); one broken reply not holding up the rest.

## Set up for real

The inbox (`notifications\server`) must be deployed first: you need its `inbox_url` and the
**messages** token from `tools\new_tokens.py`.

### 1. Deploy this service

```
cd terraform
terraform init
terraform apply -var "inbox_url=https://....lambda-url.us-east-1.on.aws"
```

It prints `slack_events_url`.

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

### 3. Slack

1. [api.slack.com/apps](https://api.slack.com/apps) > **Create New App** > **From an app manifest**,
   pick your workspace, paste [tools/slack-app-manifest.json](tools/slack-app-manifest.json) and
   replace `request_url` with `slack_events_url` from step 1.
2. **Install to Workspace** (your workspace admin may need to approve it).
3. Copy the **Signing Secret** (Basic Information) and the **User OAuth Token** (`xoxp-...`,
   OAuth & Permissions).
4. On Event Subscriptions, Slack checks the URL once and should show **Verified**.

### 4. Store the secrets

```
powershell -ExecutionPolicy Bypass -File tools\put-secrets.ps1
```

It asks for the messages token, the Slack secret and token, and the three Gmail values of the main
account, without showing them. They are stored encrypted in AWS Parameter Store. A platform you
leave empty stays off.

### 5. Choose who matters

Edit [src/rules.json](src/rules.json): add names or addresses under `people` (always right away)
and `muted` (never), change `urgentWords`, add Slack `keywords`, or move Slack group messages,
threads or `@here` between `"now"`, `"later"` and `"drop"`. Then `terraform apply` again.

## Files

```
src/handler.py      Lambda entry: Slack's URL and the schedule
src/service.py      the work: Slack events, Gmail checks, sending replies
src/slack.py        Slack: request signatures, message cleanup, API calls
src/gmail.py        Gmail: sign-in refresh, reading new mail, building replies
src/rules.py        now / later / drop, with src/rules.json
src/inbox.py        talks to the inbox API
src/state.py        small state: Gmail reading position, cached Slack names
src/fakes.py        stand-in Slack and Gmail for tests and --fake (not deployed)
local_server.py     runs the service on this PC
tools/              Gmail sign-in, Slack app manifest, secrets, simulator
terraform/          the AWS setup
```

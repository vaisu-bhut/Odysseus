# What AWS costs for the calm phone

Written 17 Nov 2026, for one person using everything every day. Short version: **$0 a month for
everything except the voice-note recordings, which cost a few cents a month after the first year.**
The three services (inbox, messages, notes) use only AWS's always-free allowances, which do not
end after a year.

## What runs, and how much of the free allowance it uses

Worst case: the PC on around the clock (Calm Inbox checks messages every 30 seconds and notes
every minute), Gmail checked every 2 minutes, the phone checking every 15 minutes.

| Part | Use a month | Always free | Share used |
|---|---|---|---|
| Lambda requests (3 functions) | about 160,000 | 1,000,000 | 16% |
| Lambda compute (128 MB, Arm) | about 7,000 GB-seconds | 400,000 | under 2% |
| DynamoDB capacity (3 tables and 1 index) | 15 read + 15 write units | 25 + 25 | 60% |
| DynamoDB storage | a few MB | 25 GB | nothing |
| EventBridge Scheduler (the 2-minute Gmail tick) | 21,600 runs | 14,000,000 | nothing |
| Logs (kept 7 days) | a few MB | 5 GB | nothing |
| Secrets (SSM Parameter Store, standard) | a handful | free | nothing |
| Data out | well under 1 GB | 100 GB | nothing |
| Budget alert ($1 a month, emails you) | 1 | free | nothing |
| Request-flood alarms (CloudWatch: inbox and notes) | 2 | 10 alarms | 20% |
| Alarm emails (SNS) | none, unless something is wrong | 1,000 emails | nothing |

Not used on purpose, because they bill by the hour or from the first request: API Gateway, NAT
gateways, EC2, RDS, Secrets Manager and on-demand DynamoDB. Gmail's and Slack's APIs are free.

## The one part that costs money: recordings

Voice notes are about 0.5 MB a minute. At 10 minutes a day that is about 150 MB a month, so about
1.8 GB after a year. S3 storage is about $0.023 per GB a month: **about 4 cents a month after a
year, 8 cents after two.** Uploads and downloads add a fraction of a cent. New AWS accounts get
credits that cover this at first.

## What to watch

- **The account plan.** New AWS accounts start on a Free plan with credits for up to 6 months.
  Upgrade to the Paid plan before it ends, or AWS closes the account. Upgrading costs nothing by
  itself; the always-free allowances stay.
- **Bots.** The three addresses are public (requests without the right token are refused). A
  flood of refused requests still counts as Lambda requests: free up to 1 million a month, then
  $0.20 per million. That is the only realistic way to pay more, and two alerts email you before
  it gets there:
  - **Request-flood alarms** on the inbox and notes functions, within the hour of more than 1,000
    (inbox) or 600 (notes) requests. Normal use is about 160 and 60 an hour. They are 2 of the 10
    CloudWatch alarms that are always free.
  - **The $1 budget** in the inbox's Terraform: an email when real spending passes $0.50 and $1
    in a month. Credits are left out, so they cannot hide real usage. Its third email, "the month
    is forecast to pass $1", only starts once AWS has about 5 weeks of billing history.
  - `alert_email` is required in both the inbox's and the notes service's Terraform settings.
    The alarms email through SNS: after the first `terraform apply` of each, AWS sends a
    subscription confirmation email. Click it once, or the alarm emails never arrive. (The budget
    emails need no confirmation.)
- **More services later.** Telegram and WhatsApp need an always-on box (see
  `messages-from-everywhere.md`): $0 at home, or a few dollars a month in the cloud.

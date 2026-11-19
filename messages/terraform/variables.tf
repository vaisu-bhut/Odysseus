variable "region" {
  description = "AWS region. Use the same one as the inbox."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Name for the function, table, roles, schedule, and the Parameter Store folder (/<name>/)."
  type        = string
  default     = "calm-messages"
}

variable "inbox_url" {
  description = "The inbox address: inbox_url from notifications/server/terraform."
  type        = string
}

variable "every_minutes" {
  description = "Minutes between Gmail checks (replies are sent on the same beat)."
  type        = number
  default     = 2
}

variable "alert_email" {
  description = "Where the alarms are mailed (too many calls, failed runs, calls turned away). AWS asks you to confirm it once."
  type        = string
}

variable "max_invocations_per_hour" {
  description = "Calls in an hour above which you get a mail. Normal use is the schedule (30 an hour) plus one per Slack message; see the alarm in main.tf."
  type        = number
  default     = 1000
}

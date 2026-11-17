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

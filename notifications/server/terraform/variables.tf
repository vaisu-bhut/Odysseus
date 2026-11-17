variable "region" {
  description = "AWS region for the inbox."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Name used for the function, table, role and log group."
  type        = string
  default     = "calm-inbox"
}

variable "tokens_json" {
  description = "Token hashes and scopes, written by tools/new_tokens.py into tokens.auto.tfvars."
  type        = string
  sensitive   = true
}

variable "ttl_days" {
  description = "Days a message is kept before it deletes itself."
  type        = number
  default     = 30
}

variable "cors_origins" {
  description = "Web origins allowed to call the API from a browser engine (the Tauri PC widget)."
  type        = list(string)
  default     = ["http://tauri.localhost", "tauri://localhost"]
}

variable "alert_email" {
  description = "Email for the $1/month budget alert. Leave empty for no alert."
  type        = string
  default     = ""
}

variable "region" {
  description = "AWS region for the notes service."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Name used for the function, table, bucket, role and log group."
  type        = string
  default     = "calm-notes"
}

variable "tokens_json" {
  description = "Token hashes and scopes, written by tools/new_tokens.py into tokens.auto.tfvars."
  type        = string
  sensitive   = true
}

variable "cors_origins" {
  description = "Web origins allowed to call the API and fetch recordings from a browser engine (the Tauri PC widget)."
  type        = list(string)
  default     = ["http://tauri.localhost", "tauri://localhost"]
}

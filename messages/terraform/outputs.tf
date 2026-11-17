output "slack_events_url" {
  description = "Paste this into the Slack app as the Event Subscriptions request URL."
  value       = "${trimsuffix(aws_lambda_function_url.fn.function_url, "/")}/slack/events"
}

output "secrets_folder" {
  description = "Parameter Store folder that tools/put-secrets.ps1 fills."
  value       = "/${var.name}/"
}

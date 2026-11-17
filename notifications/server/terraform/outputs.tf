output "inbox_url" {
  description = "Put this URL in the phone app and the PC widget."
  value       = aws_lambda_function_url.api.function_url
}

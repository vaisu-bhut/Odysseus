output "notes_url" {
  description = "Put this URL in the Notes app on the phone and in Calm Inbox on the PC."
  value       = aws_lambda_function_url.api.function_url
}

output "audio_bucket" {
  description = "The private bucket that holds the voice recordings."
  value       = aws_s3_bucket.audio.bucket
}

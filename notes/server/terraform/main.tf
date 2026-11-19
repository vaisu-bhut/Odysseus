# The notes service in AWS: one Lambda function with a public URL (every route but /health checks
# the bearer token), one DynamoDB table with a change index, one private S3 bucket for the voice
# recordings, and a request-flood alarm that emails you. At personal volume all of it stays inside
# AWS's free tiers, except S3 storage after the first year (about $0.02 per GB a month: years of
# voice notes cost cents).

terraform {
  required_version = ">= 1.6"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    archive = {
      source  = "hashicorp/archive"
      version = "~> 2.4"
    }
  }
}

provider "aws" {
  region = var.region
}

data "aws_caller_identity" "me" {}

# ------------------------------------------------------------------ table

resource "aws_dynamodb_table" "notes" {
  name = "${var.name}-notes"
  # Provisioned, covered by the always-free 25 read and 25 write units per account (the inbox
  # takes 5 + 5 and the messages service 5 + 5). On-demand would be billed from the first request.
  billing_mode   = "PROVISIONED"
  read_capacity  = 3
  write_capacity = 3
  hash_key       = "pk"

  attribute {
    name = "pk"
    type = "S"
  }
  attribute {
    name = "feed"
    type = "S"
  }
  attribute {
    name = "changed"
    type = "S"
  }

  # Notes in the order they changed, so the PC reads only what is new.
  global_secondary_index {
    name            = "byChange"
    hash_key        = "feed"
    range_key       = "changed"
    projection_type = "ALL"
    read_capacity   = 2
    write_capacity  = 2
  }

  # Only deleted notes have expiresAt: they are forgotten after 90 days. Live notes never expire.
  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }

  point_in_time_recovery {
    enabled = false # costs extra; the phone keeps its own copy of every note
  }
}

# ------------------------------------------------------------------ recordings

resource "aws_s3_bucket" "audio" {
  bucket_prefix = "${var.name}-audio-"
}

resource "aws_s3_bucket_public_access_block" "audio" {
  bucket                  = aws_s3_bucket.audio.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "audio" {
  bucket = aws_s3_bucket.audio.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "audio" {
  bucket = aws_s3_bucket.audio.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# Calm Inbox fetches a recording with its short-lived link when it saves notes to a folder.
resource "aws_s3_bucket_cors_configuration" "audio" {
  bucket = aws_s3_bucket.audio.id
  cors_rule {
    allowed_methods = ["GET"]
    allowed_origins = var.cors_origins
    allowed_headers = ["*"]
    max_age_seconds = 3600
  }
}

# Uploads that were started but never finished are cleaned up.
resource "aws_s3_bucket_lifecycle_configuration" "audio" {
  bucket = aws_s3_bucket.audio.id
  rule {
    id     = "abort-unfinished-uploads"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

# ------------------------------------------------------------------ function

data "archive_file" "code" {
  type        = "zip"
  source_dir  = "${path.module}/../src"
  output_path = "${path.module}/build/notes.zip"
  excludes    = ["__pycache__"]
}

resource "aws_cloudwatch_log_group" "api" {
  name              = "/aws/lambda/${var.name}"
  retention_in_days = 7
}

resource "aws_iam_role" "api" {
  name = "${var.name}-lambda"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "lambda.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

# Only what the function needs: its table and index, the recordings folder of its bucket, its logs.
resource "aws_iam_role_policy" "api" {
  name = "${var.name}-access"
  role = aws_iam_role.api.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query"]
        Resource = [aws_dynamodb_table.notes.arn, "${aws_dynamodb_table.notes.arn}/index/byChange"]
      },
      {
        # The upload and playback links are signed with these rights.
        Effect   = "Allow"
        Action   = ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"]
        Resource = "${aws_s3_bucket.audio.arn}/audio/*"
      },
      {
        # Lets "is the recording there yet?" answer "not found" instead of "forbidden". The bucket
        # holds nothing but these recordings.
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.audio.arn
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.api.arn}:*"
      }
    ]
  })
}

resource "aws_lambda_function" "api" {
  function_name    = var.name
  role             = aws_iam_role.api.arn
  runtime          = "python3.13"
  architectures    = ["arm64"]
  handler          = "handler.lambda_handler"
  filename         = data.archive_file.code.output_path
  source_code_hash = data.archive_file.code.output_base64sha256
  memory_size      = 128
  timeout          = 10

  environment {
    variables = {
      TABLE_NAME = aws_dynamodb_table.notes.name
      BUCKET     = aws_s3_bucket.audio.bucket
      TOKENS     = var.tokens_json
    }
  }

  depends_on = [aws_cloudwatch_log_group.api, aws_iam_role_policy.api]
}

# ------------------------------------------------------------------ public URL

resource "aws_lambda_function_url" "api" {
  function_name      = aws_lambda_function.api.function_name
  authorization_type = "NONE"

  cors {
    allow_origins = var.cors_origins
    allow_methods = ["GET", "PUT", "POST"]
    allow_headers = ["authorization", "content-type"]
    max_age       = 3600
  }
}

# Since October 2025 a public function URL needs both of these. The second one is limited to
# calls that come through the function URL, so the function cannot be invoked any other way.
resource "aws_lambda_permission" "url" {
  statement_id           = "PublicFunctionUrl"
  action                 = "lambda:InvokeFunctionUrl"
  function_name          = aws_lambda_function.api.function_name
  principal              = "*"
  function_url_auth_type = "NONE"
}

resource "aws_lambda_permission" "invoke_via_url" {
  statement_id             = "InvokeViaFunctionUrl"
  action                   = "lambda:InvokeFunction"
  function_name            = aws_lambda_function.api.function_name
  principal                = "*"
  invoked_via_function_url = true
}

# ------------------------------------------------------------------ flood alarm

# Alarm emails go through this topic. After the first apply AWS sends a "Subscription
# Confirmation" email: click its link once, or alarm emails never arrive. (Not encrypted with
# the AWS managed key on purpose: CloudWatch alarms cannot publish to a topic that uses it.)
resource "aws_sns_topic" "alerts" {
  name = "${var.name}-alerts"
}

resource "aws_sns_topic_subscription" "alerts_email" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

# A flood of requests to the public URL: a bot, or a client stuck in a loop. Normal use is about
# 60 requests an hour around the clock (Calm Inbox checks every minute), plus one for each text
# note and two for each voice note (its upload link, then the note) and one for each recording
# played. 600 in an hour is ten times that, so the phone catching up on 100 queued voice notes
# stays under it, while a flood is flagged within the hour. A restore onto a new phone, or a first
# export to a folder, that fetches hundreds of recordings at once can pass it: that one email is
# expected.
#
# No reserved concurrency to cap the function: a new account may run only 10 functions at once
# in total, and AWS always keeps 10 of those unreserved, so any reservation is refused.
resource "aws_cloudwatch_metric_alarm" "flood" {
  alarm_name          = "${var.name}-request-flood"
  alarm_description   = "Over 600 requests in an hour to the notes service's public URL. Normal use is about 60."
  namespace           = "AWS/Lambda"
  metric_name         = "Invocations"
  dimensions          = { FunctionName = aws_lambda_function.api.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 1
  threshold           = 600
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching" # an hour without requests is fine
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

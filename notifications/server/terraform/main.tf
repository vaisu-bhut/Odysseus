# The inbox in AWS: one Lambda function with a public URL, one DynamoDB table, a $1 budget and a
# request-flood alarm that email you. Everything here fits AWS's always-free allowances at
# personal volume:
#   Lambda (1M requests a month), DynamoDB (25 GB, 25 provisioned read/write units),
#   function URLs (no charge of their own), CloudWatch logs (kept 7 days), CloudWatch alarms
#   (10), SNS email (1,000 a month), budgets (no charge).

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

# ------------------------------------------------------------------ table

resource "aws_dynamodb_table" "inbox" {
  name = "${var.name}-inbox"
  # Provisioned at 5 read / 5 write units: covered by the always-free 25 of each per account
  # (the messages service's table takes 5 + 5 more). Each stored message is one small
  # transaction of two writes, so 5 units keep up when a backlog arrives at once.
  # (On-demand mode would be billed from the first request.)
  billing_mode   = "PROVISIONED"
  read_capacity  = 5
  write_capacity = 5
  hash_key       = "pk"
  range_key      = "sk"

  attribute {
    name = "pk"
    type = "S"
  }
  attribute {
    name = "sk"
    type = "S"
  }

  # Messages and their duplicate-check records delete themselves after ttl_days.
  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }
}

# ------------------------------------------------------------------ function

data "archive_file" "code" {
  type        = "zip"
  source_dir  = "${path.module}/../src"
  output_path = "${path.module}/build/lambda.zip"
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

# Only what the function needs: its own table and its own log group.
resource "aws_iam_role_policy" "api" {
  name = "${var.name}-access"
  role = aws_iam_role.api.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:Query", "dynamodb:DeleteItem"]
        Resource = aws_dynamodb_table.inbox.arn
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
  timeout          = 5

  environment {
    variables = {
      TABLE_NAME = aws_dynamodb_table.inbox.name
      TOKENS     = var.tokens_json
      TTL_DAYS   = tostring(var.ttl_days)
    }
  }

  depends_on = [aws_cloudwatch_log_group.api, aws_iam_role_policy.api]
}

# ------------------------------------------------------------------ public URL

# The URL itself is public; every route except /health checks the bearer token.
resource "aws_lambda_function_url" "api" {
  function_name      = aws_lambda_function.api.function_name
  authorization_type = "NONE"

  cors {
    allow_origins = var.cors_origins
    allow_methods = ["GET", "POST", "DELETE"]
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

# ------------------------------------------------------------------ cost and flood alarms

# An email when the month's real spending passes $0.50 and then $1, and when AWS forecasts it
# will pass $1. Forecasts only start once AWS has about 5 weeks of billing history, so the two
# actual-spend emails are the ones that work from the first day. Credits are left out: a new
# account's credits would otherwise turn real usage into a $0 bill and no email.
resource "aws_budgets_budget" "monthly" {
  name         = "${var.name}-monthly"
  budget_type  = "COST"
  limit_amount = "1"
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  cost_types {
    include_credit = false
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 50
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.alert_email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.alert_email]
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.alert_email]
  }
}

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
# 160 requests an hour around the clock: the PC every 30 seconds (120), the phone every 15
# minutes (4 checks of 2 requests), the messages service every 2 minutes (30), plus one for each
# note, message and reply. 1,000 in an hour is over six times that, so a backlog of a few hundred
# messages stays under it, while a flood is flagged within the hour. Even 1,000 an hour all month
# (720,000) plus normal use would still fit in the free million requests.
#
# No reserved concurrency to cap the function: a new account may run only 10 functions at once
# in total, and AWS always keeps 10 of those unreserved, so any reservation is refused.
resource "aws_cloudwatch_metric_alarm" "flood" {
  alarm_name          = "${var.name}-request-flood"
  alarm_description   = "Over 1,000 requests in an hour to the inbox's public URL. Normal use is about 160."
  namespace           = "AWS/Lambda"
  metric_name         = "Invocations"
  dimensions          = { FunctionName = aws_lambda_function.api.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 1
  threshold           = 1000
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching" # an hour without requests is fine
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

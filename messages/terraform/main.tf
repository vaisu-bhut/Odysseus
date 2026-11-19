# The messages service in AWS: one Lambda function, called by Slack (function URL) and by a
# schedule every few minutes (Gmail check + sending replies). Its secrets live in Systems Manager
# Parameter Store (free standard tier), put there by tools/put-secrets.ps1, never in Terraform.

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

locals {
  ssm_prefix = "/${var.name}/"
}

# ------------------------------------------------------------------ state table

resource "aws_dynamodb_table" "state" {
  name           = "${var.name}-state"
  billing_mode   = "PROVISIONED" # covered by the always-free 25 units, with the index below and the inbox table's 5
  read_capacity  = 5
  write_capacity = 5
  hash_key       = "k"

  attribute {
    name = "k"
    type = "S"
  }

  # Messages waiting for the inbox are one item each, listed in order by this index (q: which
  # list, s: "<sentAt>|<id>"). Only waiting items have q, so the index holds nothing else.
  attribute {
    name = "q"
    type = "S"
  }

  attribute {
    name = "s"
    type = "S"
  }

  global_secondary_index {
    name            = "queue"
    hash_key        = "q"
    range_key       = "s"
    projection_type = "KEYS_ONLY" # each message is then read from the table itself, consistently
    read_capacity   = 2
    write_capacity  = 2
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }
}

# ------------------------------------------------------------------ function

data "archive_file" "code" {
  type        = "zip"
  source_dir  = "${path.module}/../src"
  output_path = "${path.module}/build/messages.zip"
  excludes    = ["__pycache__", "fakes.py"]
}

resource "aws_cloudwatch_log_group" "fn" {
  name              = "/aws/lambda/${var.name}"
  retention_in_days = 7
}

resource "aws_iam_role" "fn" {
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

resource "aws_iam_role_policy" "fn" {
  name = "${var.name}-access"
  role = aws_iam_role.fn.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        # UpdateItem: moving the old single list of waiting messages over, once.
        Effect   = "Allow"
        Action   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:DeleteItem"]
        Resource = aws_dynamodb_table.state.arn
      },
      {
        # The messages waiting for the inbox, oldest first.
        Effect   = "Allow"
        Action   = ["dynamodb:Query"]
        Resource = "${aws_dynamodb_table.state.arn}/index/queue"
      },
      {
        # The folder in both forms (the code asks for "/<name>/"), and the secrets in it.
        Effect = "Allow"
        Action = ["ssm:GetParametersByPath"]
        Resource = [
          "arn:aws:ssm:${var.region}:${data.aws_caller_identity.me.account_id}:parameter/${var.name}",
          "arn:aws:ssm:${var.region}:${data.aws_caller_identity.me.account_id}:parameter/${var.name}/*",
        ]
      },
      {
        # Reading SecureString values encrypted with the account's default SSM key.
        Effect    = "Allow"
        Action    = ["kms:Decrypt"]
        Resource  = "*"
        Condition = { StringEquals = { "kms:ViaService" = "ssm.${var.region}.amazonaws.com" } }
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.fn.arn}:*"
      }
    ]
  })
}

resource "aws_lambda_function" "fn" {
  function_name    = var.name
  role             = aws_iam_role.fn.arn
  runtime          = "python3.13"
  architectures    = ["arm64"]
  handler          = "handler.lambda_handler"
  filename         = data.archive_file.code.output_path
  source_code_hash = data.archive_file.code.output_base64sha256
  memory_size      = 128
  timeout          = 60

  environment {
    variables = {
      INBOX_URL   = var.inbox_url
      STATE_TABLE = aws_dynamodb_table.state.name
      SSM_PREFIX  = local.ssm_prefix
    }
  }

  depends_on = [aws_cloudwatch_log_group.fn, aws_iam_role_policy.fn]
}

# The schedule invokes the function asynchronously. Lambda would retry a failed or timed-out
# tick about a minute later, on top of the next scheduled one; the next tick is retry enough.
resource "aws_lambda_function_event_invoke_config" "fn" {
  function_name          = aws_lambda_function.fn.function_name
  maximum_retry_attempts = 0
}

# ------------------------------------------------------------------ Slack's way in

# Public URL; every Slack request is checked against the Slack signing secret, and anything else
# is turned away at once. A cap on runs at the same time (reserved concurrency) would also cap
# what a flood of calls costs, but a new account has 10 concurrent executions in all and AWS
# keeps 10 unreserved, so none can be reserved. The alarms at the end report a flood instead.
resource "aws_lambda_function_url" "fn" {
  function_name      = aws_lambda_function.fn.function_name
  authorization_type = "NONE"
}

resource "aws_lambda_permission" "url" {
  statement_id           = "PublicFunctionUrl"
  action                 = "lambda:InvokeFunctionUrl"
  function_name          = aws_lambda_function.fn.function_name
  principal              = "*"
  function_url_auth_type = "NONE"
}

resource "aws_lambda_permission" "invoke_via_url" {
  statement_id             = "InvokeViaFunctionUrl"
  action                   = "lambda:InvokeFunction"
  function_name            = aws_lambda_function.fn.function_name
  principal                = "*"
  invoked_via_function_url = true
}

# ------------------------------------------------------------------ schedule

resource "aws_iam_role" "scheduler" {
  name = "${var.name}-scheduler"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "scheduler.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy" "scheduler" {
  name = "${var.name}-invoke"
  role = aws_iam_role.scheduler.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "lambda:InvokeFunction"
      Resource = aws_lambda_function.fn.arn
    }]
  })
}

# Every few minutes: check Gmail, send replies written on the phone.
resource "aws_scheduler_schedule" "tick" {
  name                = "${var.name}-tick"
  schedule_expression = "rate(${var.every_minutes} minutes)"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_lambda_function.fn.arn
    role_arn = aws_iam_role.scheduler.arn
    input    = jsonencode({ tick = true })
    retry_policy {
      maximum_retry_attempts = 0 # the next tick is only minutes away
    }
  }
}

# ------------------------------------------------------------------ alarms (by email)

# AWS sends a confirmation mail first; the alarms reach you once its link is clicked.
resource "aws_sns_topic" "alerts" {
  name = "${var.name}-alerts"
}

resource "aws_sns_topic_subscription" "alerts_email" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

# Calls in an hour: the schedule makes 60 / every_minutes of them (30 at every 2 minutes) and
# Slack one per message in your DMs and channels, plus a retry now and then: a few hundred in a
# busy hour. More than max_invocations_per_hour (1,000 unless changed) means something else is
# calling the public URL. Even 1,000 every hour of a month (about 730,000) stays in the free
# million requests, so the mail comes before any cost does.
resource "aws_cloudwatch_metric_alarm" "invocations" {
  alarm_name          = "${var.name}-invocations"
  alarm_description   = "More calls in an hour than normal use makes: something else may be calling the public URL."
  namespace           = "AWS/Lambda"
  metric_name         = "Invocations"
  dimensions          = { FunctionName = aws_lambda_function.fn.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 1
  threshold           = var.max_invocations_per_hour
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

# A run that failed outright: a crash, or cut off at the 60 second limit. Ordinary errors (Gmail
# or the inbox down) are logged by the run itself and do not count here.
resource "aws_cloudwatch_metric_alarm" "errors" {
  alarm_name          = "${var.name}-errors"
  alarm_description   = "The messages function failed outright. Its log group shows why."
  namespace           = "AWS/Lambda"
  metric_name         = "Errors"
  dimensions          = { FunctionName = aws_lambda_function.fn.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

# Calls Lambda turned away: more runs at once than the account allows (10 on a new account).
resource "aws_cloudwatch_metric_alarm" "throttles" {
  alarm_name          = "${var.name}-throttles"
  alarm_description   = "Lambda turned calls away: more at once than the account allows. Slack retries, but a flood can crowd out the schedule."
  namespace           = "AWS/Lambda"
  metric_name         = "Throttles"
  dimensions          = { FunctionName = aws_lambda_function.fn.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
}

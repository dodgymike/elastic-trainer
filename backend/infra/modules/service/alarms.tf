locals {
  function_alarms = {
    "api-errors"    = { function = aws_lambda_function.api.function_name, metric = "Errors" }
    "api-throttles" = { function = aws_lambda_function.api.function_name, metric = "Throttles" }
    "sweep-errors"  = { function = aws_lambda_function.sweep.function_name, metric = "Errors" }
  }
}

# No KMS key on the topic: alarms cannot publish through the AWS-managed SNS key.
resource "aws_sns_topic" "alarms" {
  name = "${local.prefix}alarms"
  tags = local.tags
}

resource "aws_sns_topic_policy" "alarms" {
  arn = aws_sns_topic.alarms.arn

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      for service, source_arn in {
        "cloudwatch.amazonaws.com" = "arn:aws:cloudwatch:${local.region}:${local.account_id}:alarm:${local.prefix}*"
        "budgets.amazonaws.com"    = "arn:aws:budgets::${local.account_id}:budget/${local.prefix}monthly"
        } : {
        Sid       = trimsuffix(service, ".amazonaws.com") # SNS refuses statements without unique ids
        Effect    = "Allow"
        Principal = { Service = service }
        Action    = "sns:Publish"
        Resource  = aws_sns_topic.alarms.arn
        Condition = {
          StringEquals = { "aws:SourceAccount" = local.account_id }
          ArnLike      = { "aws:SourceArn" = source_arn }
        }
      }
    ]
  })
}

resource "aws_sns_topic_subscription" "email" {
  topic_arn = aws_sns_topic.alarms.arn
  protocol  = "email"
  endpoint  = var.alarm_email
}

resource "aws_cloudwatch_metric_alarm" "function" {
  for_each = local.function_alarms

  alarm_name          = "${local.prefix}${each.key}"
  namespace           = "AWS/Lambda"
  metric_name         = each.value.metric
  dimensions          = { FunctionName = each.value.function }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags
}

# Separate short resumes can each put one 503 in a period, so only six periods in a row (30 minutes) raise it.
resource "aws_cloudwatch_metric_alarm" "api_5xx" {
  alarm_name          = "${local.prefix}api-5xx"
  namespace           = "AWS/ApiGateway"
  metric_name         = "5xx"
  dimensions          = { ApiId = aws_apigatewayv2_api.main.id }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 6
  datapoints_to_alarm = 6
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags
}

# Every storage failure is a 503, so only one whose cause names a resuming database is left out.
resource "aws_cloudwatch_log_metric_filter" "server_errors" {
  name           = "${local.prefix}server-errors"
  log_group_name = aws_cloudwatch_log_group.api.name
  pattern        = "{ $.status >= 500 && ($.status != 503 || $.cause != \"*DatabaseResumingException*\") }"

  metric_transformation {
    name      = "server-errors"
    namespace = trimsuffix(local.prefix, "-")
    value     = "1"
  }
}

resource "aws_cloudwatch_metric_alarm" "api_server_errors" {
  alarm_name          = "${local.prefix}api-server-errors"
  namespace           = aws_cloudwatch_log_metric_filter.server_errors.metric_transformation[0].namespace
  metric_name         = aws_cloudwatch_log_metric_filter.server_errors.metric_transformation[0].name
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags
}

# 26 hourly periods, so a daily run that drifts a little does not raise it.
resource "aws_cloudwatch_metric_alarm" "sweep_missed" {
  alarm_name          = "${local.prefix}sweep-missed"
  namespace           = "AWS/Lambda"
  metric_name         = "Invocations"
  dimensions          = { FunctionName = aws_lambda_function.sweep.function_name }
  statistic           = "Sum"
  period              = 3600
  evaluation_periods  = 26
  datapoints_to_alarm = 26
  comparison_operator = "LessThanThreshold"
  threshold           = 1
  treat_missing_data  = "breaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags
}

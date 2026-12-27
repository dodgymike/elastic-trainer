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

resource "aws_cloudwatch_metric_alarm" "api_5xx" {
  alarm_name          = "${local.prefix}api-5xx"
  namespace           = "AWS/ApiGateway"
  metric_name         = "5xx"
  dimensions          = { ApiId = aws_apigatewayv2_api.main.id }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags
}

# These two metrics emit by TableName alone; SystemErrors and ThrottledRequests also need Operation.
resource "aws_cloudwatch_metric_alarm" "table_throttles" {
  alarm_name          = "${local.prefix}table-throttles"
  evaluation_periods  = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  tags                = local.tags

  metric_query {
    id          = "total"
    expression  = "SUM([reads, writes])"
    return_data = true
  }

  dynamic "metric_query" {
    for_each = { reads = "ReadThrottleEvents", writes = "WriteThrottleEvents" }

    content {
      id = metric_query.key

      metric {
        namespace   = "AWS/DynamoDB"
        metric_name = metric_query.value
        dimensions  = { TableName = local.active_table_name }
        stat        = "Sum"
        period      = 300
      }
    }
  }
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

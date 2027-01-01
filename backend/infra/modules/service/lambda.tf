resource "aws_lambda_function" "api" {
  function_name    = "${local.prefix}api"
  role             = aws_iam_role.api.arn
  runtime          = "provided.al2023"
  architectures    = ["arm64"]
  handler          = "bootstrap"
  filename         = var.api_zip_path
  source_code_hash = filebase64sha256(var.api_zip_path)
  timeout          = var.api_timeout
  memory_size      = var.api_memory_size

  reserved_concurrent_executions = var.api_reserved_concurrency

  tracing_config {
    mode = "PassThrough"
  }

  logging_config {
    log_format = "JSON"
    log_group  = aws_cloudwatch_log_group.api.name
  }

  # Bare key ids: an id can appear in a public token header, and an ARN holds the account id.
  environment {
    variables = merge(local.database_environment, {
      SIGNING_KEY_ID     = aws_kms_key.signing.key_id
      MAC_KEY_ID         = aws_kms_key.mac.key_id
      ACCOUNT_MAC_KEY_ID = aws_kms_key.mac.key_id
      GOOGLE_CLIENT_ID   = var.google_client_id
      TOKEN_ISSUER       = local.token_url
      TOKEN_AUDIENCE     = local.token_url
    }, local.origin_lock_environment, local.web_environment)
  }

  tags = local.tags

  depends_on = [aws_cloudwatch_log_group.api, aws_iam_role_policy.api]
}

resource "aws_lambda_function" "sweep" {
  function_name    = "${local.prefix}sweep"
  role             = aws_iam_role.sweep.arn
  runtime          = "provided.al2023"
  architectures    = ["arm64"]
  handler          = "bootstrap"
  filename         = var.sweep_zip_path
  source_code_hash = filebase64sha256(var.sweep_zip_path)
  timeout          = var.sweep_timeout
  memory_size      = var.sweep_memory_size

  reserved_concurrent_executions = var.sweep_reserved_concurrency

  tracing_config {
    mode = "PassThrough"
  }

  logging_config {
    log_format = "JSON"
    log_group  = aws_cloudwatch_log_group.sweep.name
  }

  environment {
    variables = local.database_environment
  }

  tags = local.tags

  depends_on = [aws_cloudwatch_log_group.sweep, aws_iam_role_policy.sweep]
}

# A failed run is not repeated: the next daily run goes on with what is left. The database keeps the day's maximum.
resource "aws_lambda_function_event_invoke_config" "sweep" {
  function_name          = aws_lambda_function.sweep.function_name
  maximum_retry_attempts = 0
}

resource "aws_cloudwatch_event_rule" "sweep" {
  name                = "${local.prefix}sweep"
  schedule_expression = var.sweep_schedule
  tags                = local.tags
}

resource "aws_cloudwatch_event_target" "sweep" {
  rule      = aws_cloudwatch_event_rule.sweep.name
  target_id = "${local.prefix}sweep"
  arn       = aws_lambda_function.sweep.arn
}

resource "aws_lambda_permission" "sweep" {
  statement_id  = "${local.prefix}sweep"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.sweep.function_name
  principal     = "events.amazonaws.com"
  source_arn    = aws_cloudwatch_event_rule.sweep.arn
}

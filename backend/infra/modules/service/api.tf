resource "aws_apigatewayv2_api" "main" {
  name                         = "${local.prefix}api"
  protocol_type                = "HTTP"
  disable_execute_api_endpoint = var.disable_execute_api_endpoint
  tags                         = local.tags
}

resource "aws_apigatewayv2_integration" "api" {
  api_id                 = aws_apigatewayv2_api.main.id
  integration_type       = "AWS_PROXY"
  integration_method     = "POST"
  integration_uri        = aws_lambda_function.api.invoke_arn
  payload_format_version = "2.0"
  # The maximum. AWS says a resume takes about 15 s, longer after a long pause; the code answers 503 before this.
  timeout_milliseconds = 30000
}

resource "aws_apigatewayv2_route" "default" {
  api_id    = aws_apigatewayv2_api.main.id
  route_key = "$default"
  target    = "integrations/${aws_apigatewayv2_integration.api.id}"
}

# A separate route so that sign-in can be throttled on its own.
resource "aws_apigatewayv2_route" "auth" {
  api_id    = aws_apigatewayv2_api.main.id
  route_key = "ANY /v1/auth/{proxy+}"
  target    = "integrations/${aws_apigatewayv2_integration.api.id}"
}

resource "aws_apigatewayv2_stage" "default" {
  api_id      = aws_apigatewayv2_api.main.id
  name        = "$default"
  auto_deploy = true

  default_route_settings {
    throttling_rate_limit  = var.default_rate_limit
    throttling_burst_limit = var.default_burst_limit
  }

  route_settings {
    route_key              = aws_apigatewayv2_route.auth.route_key
    throttling_rate_limit  = var.auth_rate_limit
    throttling_burst_limit = var.auth_burst_limit
  }

  # No caller address, user agent, path, identity or error message text.
  dynamic "access_log_settings" {
    for_each = var.access_logs_enabled ? [1] : []

    content {
      destination_arn = aws_cloudwatch_log_group.access.arn
      format = jsonencode({
        requestId       = "$context.requestId"
        routeKey        = "$context.routeKey"
        status          = "$context.status"
        responseLength  = "$context.responseLength"
        responseLatency = "$context.responseLatency"
        errorCode       = "$context.error.responseType"
      })
    }
  }

  tags = local.tags

  depends_on = [aws_apigatewayv2_route.auth]
}

resource "aws_lambda_permission" "api" {
  statement_id  = "${local.prefix}api"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.api.function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.main.execution_arn}/*"
}

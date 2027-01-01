locals {
  auth_routes = {
    google  = "POST /v1/auth/google"
    logout  = "POST /v1/auth/logout"
    nonce   = "POST /v1/auth/nonce"
    refresh = "POST /v1/auth/refresh"
    web     = "POST /v1/web/session"
  }
}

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

  # The Cookie header as it was sent: the event's own list has the cookies' names tidied up. cmd/api reads only this.
  request_parameters = {
    "overwrite:header.x-sent-cookie" = "$request.header.cookie"
  }
}

resource "aws_apigatewayv2_route" "default" {
  api_id    = aws_apigatewayv2_api.main.id
  route_key = "$default"
  target    = "integrations/${aws_apigatewayv2_integration.api.id}"
}

# One exact route for each sign-in call, so that each has a throttle of its own. Anything else, such as another method
# on these paths, takes the default route, and the function answers it with the contract's 404 or 405.
resource "aws_apigatewayv2_route" "auth" {
  for_each = local.auth_routes

  api_id    = aws_apigatewayv2_api.main.id
  route_key = each.value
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

  dynamic "route_settings" {
    for_each = local.auth_routes

    content {
      route_key              = route_settings.value
      throttling_rate_limit  = var.auth_rate_limit
      throttling_burst_limit = var.auth_burst_limit
    }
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

  # Settings may only name routes that exist.
  depends_on = [aws_apigatewayv2_route.auth]
}

resource "aws_lambda_permission" "api" {
  statement_id  = "${local.prefix}api"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.api.function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.main.execution_arn}/*"
}

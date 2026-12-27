# Plan-only tests against a mock provider. Account ids in mocked ARNs are empty or "ACCOUNT".
mock_provider "aws" {
  override_during = plan

  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "ACCOUNT" }
  }
  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  # A restored copy with every setting right; the bad-copy runs override one of them.
  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  override_resource {
    target = aws_dynamodb_table.main
    values = { arn = "arn:aws:dynamodb:eu-west-1::table/managed" }
  }
  override_resource {
    target = aws_kms_key.signing
    values = { arn = "arn:aws:kms:eu-west-1::key/signing", key_id = "signing-key-id" }
  }
  override_resource {
    target = aws_kms_key.mac
    values = { arn = "arn:aws:kms:eu-west-1::key/mac", key_id = "mac-key-id" }
  }
  override_resource {
    target = aws_iam_role.api
    values = { arn = "arn:aws:iam:::role/api", id = "api-role-id" }
  }
  override_resource {
    target = aws_iam_role.sweep
    values = { arn = "arn:aws:iam:::role/sweep", id = "sweep-role-id" }
  }
  override_resource {
    target = aws_cloudwatch_log_group.api
    values = { arn = "arn:aws:logs:eu-west-1::log-group:api" }
  }
  override_resource {
    target = aws_cloudwatch_log_group.sweep
    values = { arn = "arn:aws:logs:eu-west-1::log-group:sweep" }
  }
  override_resource {
    target = aws_cloudwatch_log_group.access
    values = { arn = "arn:aws:logs:eu-west-1::log-group:access" }
  }
  override_resource {
    target = aws_apigatewayv2_api.main
    values = { id = "api-id", execution_arn = "arn:aws:execute-api:eu-west-1::api-id" }
  }
  override_resource {
    target = aws_apigatewayv2_integration.api
    values = { id = "integration-id" }
  }
  override_resource {
    target = aws_lambda_function.api
    values = { arn = "arn:aws:lambda:eu-west-1::function:api", invoke_arn = "arn:aws:apigateway:eu-west-1:lambda:path/api" }
  }
  override_resource {
    target = aws_lambda_function.sweep
    values = { arn = "arn:aws:lambda:eu-west-1::function:sweep" }
  }
  override_resource {
    target = aws_cloudwatch_event_rule.sweep
    values = { arn = "arn:aws:events:eu-west-1::rule/sweep" }
  }
  override_resource {
    target = aws_sns_topic.alarms
    values = { arn = "arn:aws:sns:eu-west-1::alarms" }
  }
}

variables {
  environment      = "dev"
  api_zip_path     = "tests/fixtures/api.txt"
  sweep_zip_path   = "tests/fixtures/sweep.txt"
  google_client_id = "client-id-placeholder"
  alarm_email      = "owner@example.com"
}

# Source checks: what a plan cannot show. Terraform requires each assert to name an object, hence var.environment.
run "declared_resources" {
  command = plan

  assert {
    condition = var.environment == "dev" && (
      sort([for m in regexall("(?m)^\\s*resource\\s+\"([^\"]+)\"\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : "${m[0]}.${m[1]}"]) == sort([
        "aws_apigatewayv2_api.main", "aws_apigatewayv2_integration.api", "aws_apigatewayv2_route.auth",
        "aws_apigatewayv2_route.default", "aws_apigatewayv2_stage.default", "aws_budgets_budget.monthly",
        "aws_cloudwatch_event_rule.sweep", "aws_cloudwatch_event_target.sweep", "aws_cloudwatch_log_group.access",
        "aws_cloudwatch_log_group.api", "aws_cloudwatch_log_group.sweep", "aws_cloudwatch_metric_alarm.api_5xx",
        "aws_cloudwatch_metric_alarm.function", "aws_cloudwatch_metric_alarm.sweep_missed",
        "aws_cloudwatch_metric_alarm.table_throttles", "aws_dynamodb_table.main", "aws_iam_role.api",
        "aws_iam_role.sweep", "aws_iam_role_policy.api", "aws_iam_role_policy.sweep", "aws_kms_alias.mac",
        "aws_kms_alias.signing", "aws_kms_key.mac", "aws_kms_key.signing", "aws_lambda_function.api",
        "aws_lambda_function.sweep", "aws_lambda_permission.api", "aws_lambda_permission.sweep",
        "aws_sns_topic.alarms", "aws_sns_topic_policy.alarms", "aws_sns_topic_subscription.email",
      ])
    )
    error_message = "A resource was added or removed."
  }

  assert {
    condition = var.environment == "dev" && (
      sort([for m in regexall("(?m)^\\s*data\\s+\"([^\"]+)\"\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : "${m[0]}.${m[1]}"]) == sort([
        "aws_caller_identity.current", "aws_dynamodb_table.active", "aws_region.current",
      ])
    )
    error_message = "A data source was added or removed."
  }

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^\\s*provisioner\\s+\"", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "A provisioner block was found."
  }

  # Nothing may arrive by another route: child modules, JSON config, or policies set on the role itself.
  assert {
    condition = var.environment == "dev" && (
      length(fileset(".", "*.tf.json")) == 0 &&
      length(regexall("(?m)^\\s*(module\\s+\"|managed_policy_arns\\b|inline_policy\\b)", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "Child module, JSON config, managed policy or inline_policy found."
  }

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^\\s*prevent_destroy\\s*=\\s*true\\s*$", regex("(?ms)^  lifecycle \\{.*?^  \\}", regex("(?ms)^resource \"aws_dynamodb_table\" \"main\" \\{.*?^\\}", file("table.tf"))))) == 1
    )
    error_message = "The table must have prevent_destroy."
  }

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^\\s*prevent_destroy\\s*=\\s*true\\s*$", regex("(?ms)^  lifecycle \\{.*?^  \\}", regex("(?ms)^resource \"aws_kms_key\" \"signing\" \\{.*?^\\}", file("kms.tf"))))) == 1
    )
    error_message = "The signing key must have prevent_destroy."
  }

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^\\s*prevent_destroy\\s*=\\s*true\\s*$", regex("(?ms)^  lifecycle \\{.*?^  \\}", regex("(?ms)^resource \"aws_kms_key\" \"mac\" \\{.*?^\\}", file("kms.tf"))))) == 1
    )
    error_message = "The HMAC key must have prevent_destroy."
  }
}

run "dev_names_and_tags" {
  command = plan

  assert {
    condition = jsonencode({
      api             = aws_apigatewayv2_api.main.name
      table           = aws_dynamodb_table.main.name
      signing_key     = aws_kms_key.signing.description
      signing_alias   = aws_kms_alias.signing.name
      mac_alias       = aws_kms_alias.mac.name
      roles           = [aws_iam_role.api.name, aws_iam_role.sweep.name]
      policies        = [aws_iam_role_policy.api.name, aws_iam_role_policy.sweep.name]
      functions       = [aws_lambda_function.api.function_name, aws_lambda_function.sweep.function_name]
      permissions     = [aws_lambda_permission.api.statement_id, aws_lambda_permission.sweep.statement_id]
      rule            = [aws_cloudwatch_event_rule.sweep.name, aws_cloudwatch_event_target.sweep.target_id]
      log_groups      = [aws_cloudwatch_log_group.api.name, aws_cloudwatch_log_group.sweep.name, aws_cloudwatch_log_group.access.name]
      topic           = aws_sns_topic.alarms.name
      function_alarms = { for k, a in aws_cloudwatch_metric_alarm.function : k => a.alarm_name }
      alarms          = [aws_cloudwatch_metric_alarm.api_5xx.alarm_name, aws_cloudwatch_metric_alarm.table_throttles.alarm_name, aws_cloudwatch_metric_alarm.sweep_missed.alarm_name]
      budget          = aws_budgets_budget.monthly.name
      }) == jsonencode({
      api           = "elastic-trainer-dev-api"
      table         = "elastic-trainer-dev-data"
      signing_key   = "elastic-trainer-dev-signing"
      signing_alias = "alias/elastic-trainer-dev-signing"
      mac_alias     = "alias/elastic-trainer-dev-mac"
      roles         = ["elastic-trainer-dev-api", "elastic-trainer-dev-sweep"]
      policies      = ["elastic-trainer-dev-api", "elastic-trainer-dev-sweep"]
      functions     = ["elastic-trainer-dev-api", "elastic-trainer-dev-sweep"]
      permissions   = ["elastic-trainer-dev-api", "elastic-trainer-dev-sweep"]
      rule          = ["elastic-trainer-dev-sweep", "elastic-trainer-dev-sweep"]
      log_groups    = ["elastic-trainer-dev-api", "elastic-trainer-dev-sweep", "elastic-trainer-dev-access"]
      topic         = "elastic-trainer-dev-alarms"
      function_alarms = {
        "api-errors"    = "elastic-trainer-dev-api-errors"
        "api-throttles" = "elastic-trainer-dev-api-throttles"
        "sweep-errors"  = "elastic-trainer-dev-sweep-errors"
      }
      alarms = ["elastic-trainer-dev-api-5xx", "elastic-trainer-dev-table-throttles", "elastic-trainer-dev-sweep-missed"]
      budget = "elastic-trainer-dev-monthly"
    })
    error_message = "A dev resource name is wrong."
  }

  assert {
    condition     = startswith(aws_kms_key.mac.description, "elastic-trainer-dev-mac:")
    error_message = "The HMAC key description is wrong."
  }

  assert {
    condition = alltrue([for t in concat([
      aws_apigatewayv2_api.main.tags, aws_apigatewayv2_stage.default.tags, aws_dynamodb_table.main.tags,
      aws_kms_key.signing.tags, aws_kms_key.mac.tags, aws_iam_role.api.tags, aws_iam_role.sweep.tags,
      aws_lambda_function.api.tags, aws_lambda_function.sweep.tags, aws_cloudwatch_event_rule.sweep.tags,
      aws_cloudwatch_log_group.api.tags, aws_cloudwatch_log_group.sweep.tags, aws_cloudwatch_log_group.access.tags,
      aws_sns_topic.alarms.tags, aws_cloudwatch_metric_alarm.api_5xx.tags,
      aws_cloudwatch_metric_alarm.table_throttles.tags, aws_cloudwatch_metric_alarm.sweep_missed.tags,
      aws_budgets_budget.monthly.tags,
      ], [for a in aws_cloudwatch_metric_alarm.function : a.tags]) :
    jsonencode(t) == jsonencode({ environment = "dev", project = "elastic-trainer" })])
    error_message = "A taggable resource does not have exactly the project and environment tags."
  }
}

run "prod_names_tags_and_token_url" {
  command = plan

  variables {
    environment = "prod"
  }

  assert {
    condition = alltrue([for n in concat([
      aws_apigatewayv2_api.main.name, aws_dynamodb_table.main.name, aws_kms_key.signing.description,
      aws_kms_key.mac.description, aws_iam_role.api.name, aws_iam_role.sweep.name, aws_iam_role_policy.api.name,
      aws_iam_role_policy.sweep.name, aws_lambda_function.api.function_name, aws_lambda_function.sweep.function_name,
      aws_lambda_permission.api.statement_id, aws_lambda_permission.sweep.statement_id,
      aws_cloudwatch_event_rule.sweep.name, aws_cloudwatch_event_target.sweep.target_id,
      aws_cloudwatch_log_group.api.name, aws_cloudwatch_log_group.sweep.name, aws_cloudwatch_log_group.access.name,
      aws_sns_topic.alarms.name, aws_cloudwatch_metric_alarm.api_5xx.alarm_name,
      aws_cloudwatch_metric_alarm.table_throttles.alarm_name, aws_cloudwatch_metric_alarm.sweep_missed.alarm_name,
      aws_budgets_budget.monthly.name,
    ], [for a in aws_cloudwatch_metric_alarm.function : a.alarm_name]) : startswith(n, "elastic-trainer-prod-")])
    error_message = "A prod resource name lacks the prefix."
  }

  assert {
    condition     = aws_kms_alias.signing.name == "alias/elastic-trainer-prod-signing" && aws_kms_alias.mac.name == "alias/elastic-trainer-prod-mac"
    error_message = "A prod alias is wrong."
  }

  assert {
    condition = alltrue([for t in concat([
      aws_apigatewayv2_api.main.tags, aws_apigatewayv2_stage.default.tags, aws_dynamodb_table.main.tags,
      aws_kms_key.signing.tags, aws_kms_key.mac.tags, aws_iam_role.api.tags, aws_iam_role.sweep.tags,
      aws_lambda_function.api.tags, aws_lambda_function.sweep.tags, aws_cloudwatch_event_rule.sweep.tags,
      aws_cloudwatch_log_group.api.tags, aws_cloudwatch_log_group.sweep.tags, aws_cloudwatch_log_group.access.tags,
      aws_sns_topic.alarms.tags, aws_cloudwatch_metric_alarm.api_5xx.tags,
      aws_cloudwatch_metric_alarm.table_throttles.tags, aws_cloudwatch_metric_alarm.sweep_missed.tags,
      aws_budgets_budget.monthly.tags,
      ], [for a in aws_cloudwatch_metric_alarm.function : a.tags]) :
    jsonencode(t) == jsonencode({ environment = "prod", project = "elastic-trainer" })])
    error_message = "A prod resource has the wrong tags."
  }

  assert {
    condition = (
      aws_lambda_function.api.environment[0].variables.TOKEN_ISSUER == "https://api.trainer.elasticninja.com" &&
      aws_lambda_function.api.environment[0].variables.TOKEN_AUDIENCE == "https://api.trainer.elasticninja.com"
    )
    error_message = "Wrong prod issuer or audience."
  }
}

run "iam_and_key_policies" {
  command = plan

  assert {
    condition = alltrue([for r in [aws_iam_role.api, aws_iam_role.sweep] : jsonencode(jsondecode(r.assume_role_policy)) == jsonencode({
      Version   = "2012-10-17"
      Statement = [{ Effect = "Allow", Principal = { Service = "lambda.amazonaws.com" }, Action = "sts:AssumeRole" }]
    })])
    error_message = "A trust policy is not Lambda only."
  }

  assert {
    condition     = aws_iam_role_policy.api.role == "api-role-id" && aws_iam_role_policy.sweep.role == "sweep-role-id"
    error_message = "A policy is on the wrong role."
  }

  assert {
    condition = jsonencode(jsondecode(aws_iam_role_policy.api.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        {
          Sid    = "Table"
          Effect = "Allow"
          Action = [
            "dynamodb:ConditionCheckItem", "dynamodb:DeleteItem", "dynamodb:GetItem",
            "dynamodb:PutItem", "dynamodb:UpdateItem",
          ]
          Resource = "arn:aws:dynamodb:eu-west-1::table/managed"
        },
        { Sid = "Logs", Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "arn:aws:logs:eu-west-1::log-group:api:*" },
        { Sid = "Sign", Effect = "Allow", Action = ["kms:Sign"], Condition = { StringEquals = { "kms:SigningAlgorithm" = "ECDSA_SHA_256" } }, Resource = "arn:aws:kms:eu-west-1::key/signing" },
        { Sid = "PublicKey", Effect = "Allow", Action = ["kms:GetPublicKey"], Resource = "arn:aws:kms:eu-west-1::key/signing" },
        { Sid = "Mac", Effect = "Allow", Action = ["kms:GenerateMac"], Condition = { StringEquals = { "kms:MacAlgorithm" = "HMAC_SHA_256" } }, Resource = "arn:aws:kms:eu-west-1::key/mac" },
      ]
    })
    error_message = "The api role policy changed."
  }

  assert {
    condition = jsonencode(jsondecode(aws_iam_role_policy.sweep.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        {
          Sid    = "Table"
          Effect = "Allow"
          Action = [
            "dynamodb:DeleteItem", "dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query", "dynamodb:Scan",
            "dynamodb:UpdateItem",
          ]
          Resource = "arn:aws:dynamodb:eu-west-1::table/managed"
        },
        { Sid = "Logs", Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "arn:aws:logs:eu-west-1::log-group:sweep:*" },
      ]
    })
    error_message = "The sweep role policy changed."
  }

  assert {
    condition = jsonencode(jsondecode(aws_kms_key.signing.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        {
          Sid       = "Administration"
          Effect    = "Allow"
          Principal = { AWS = "arn:aws:iam::ACCOUNT:root" }
          Action = [
            "kms:CancelKeyDeletion", "kms:CreateAlias", "kms:DeleteAlias", "kms:DescribeKey", "kms:DisableKey",
            "kms:EnableKey", "kms:GetKeyPolicy", "kms:GetKeyRotationStatus", "kms:ListGrants", "kms:ListKeyPolicies",
            "kms:ListResourceTags", "kms:PutKeyPolicy", "kms:ScheduleKeyDeletion", "kms:TagResource",
            "kms:UntagResource", "kms:UpdateAlias", "kms:UpdateKeyDescription",
          ]
          Resource = "*"
        },
        { Sid = "Sign", Effect = "Allow", Action = ["kms:Sign"], Condition = { StringEquals = { "kms:SigningAlgorithm" = "ECDSA_SHA_256" } }, Principal = { AWS = "arn:aws:iam:::role/api" }, Resource = "*" },
        { Sid = "PublicKey", Effect = "Allow", Action = ["kms:GetPublicKey"], Principal = { AWS = "arn:aws:iam:::role/api" }, Resource = "*" },
      ]
    })
    error_message = "The signing key policy changed."
  }

  assert {
    condition = jsonencode(jsondecode(aws_kms_key.mac.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        {
          Sid       = "Administration"
          Effect    = "Allow"
          Principal = { AWS = "arn:aws:iam::ACCOUNT:root" }
          Action = [
            "kms:CancelKeyDeletion", "kms:CreateAlias", "kms:DeleteAlias", "kms:DescribeKey",
            "kms:EnableKey", "kms:GetKeyPolicy", "kms:GetKeyRotationStatus", "kms:ListGrants", "kms:ListKeyPolicies",
            "kms:ListResourceTags", "kms:PutKeyPolicy", "kms:TagResource",
            "kms:UntagResource", "kms:UpdateAlias", "kms:UpdateKeyDescription",
          ]
          Resource = "*"
        },
        { Sid = "Mac", Effect = "Allow", Action = ["kms:GenerateMac"], Condition = { StringEquals = { "kms:MacAlgorithm" = "HMAC_SHA_256" } }, Principal = { AWS = "arn:aws:iam:::role/api" }, Resource = "*" },
      ]
    })
    error_message = "The HMAC key policy changed."
  }

  assert {
    condition = (
      aws_kms_key.signing.customer_master_key_spec == "ECC_NIST_P256" && aws_kms_key.signing.key_usage == "SIGN_VERIFY" &&
      aws_kms_key.mac.customer_master_key_spec == "HMAC_256" && aws_kms_key.mac.key_usage == "GENERATE_VERIFY_MAC" &&
      aws_kms_key.signing.deletion_window_in_days == 30 && aws_kms_key.mac.deletion_window_in_days == 30 &&
      aws_kms_alias.signing.target_key_id == "signing-key-id" && aws_kms_alias.mac.target_key_id == "mac-key-id"
    )
    error_message = "Key spec, usage, deletion window or alias target is wrong."
  }

  assert {
    condition = alltrue([for k in [aws_kms_key.signing, aws_kms_key.mac] :
    k.multi_region != true && k.bypass_policy_lockout_safety_check != true])
    error_message = "A key is multi-region or bypasses the lockout safety check."
  }
}

run "defaults" {
  command = plan

  assert {
    condition = (
      aws_dynamodb_table.main.billing_mode == "PAY_PER_REQUEST" &&
      aws_dynamodb_table.main.hash_key == "pk" && aws_dynamodb_table.main.range_key == "sk" &&
      jsonencode({ for a in aws_dynamodb_table.main.attribute : a.name => a.type }) == jsonencode({ pk = "S", sk = "S" }) &&
      jsonencode([for t in aws_dynamodb_table.main.ttl : [t.attribute_name, t.enabled]]) == jsonencode([["expiresAt", true]]) &&
      aws_dynamodb_table.main.deletion_protection_enabled == true &&
      jsonencode([for p in aws_dynamodb_table.main.point_in_time_recovery : [p.enabled, p.recovery_period_in_days]]) == jsonencode([[true, 7]])
    )
    error_message = "Table settings are wrong."
  }

  assert {
    condition     = length(aws_dynamodb_table.main.replica) == 0 && aws_dynamodb_table.main.stream_enabled != true
    error_message = "The table must have no replica or stream."
  }

  assert {
    condition = (
      aws_apigatewayv2_integration.api.payload_format_version == "2.0" &&
      aws_apigatewayv2_stage.default.name == "$default" && aws_apigatewayv2_stage.default.auto_deploy == true
    )
    error_message = "Payload format or stage is wrong."
  }

  assert {
    condition = (
      alltrue([for f in [aws_lambda_function.api, aws_lambda_function.sweep] : try(length(f.layers), 0) == 0]) &&
      length(aws_apigatewayv2_api.main.cors_configuration) == 0
    )
    error_message = "Layers or CORS must not be configured."
  }

  assert {
    condition     = aws_lambda_function.api.memory_size == 256 && length(data.aws_dynamodb_table.active) == 0
    error_message = "The api must have 256 MB and no copy is looked up by default."
  }

  assert {
    condition     = output.active_table_name == "elastic-trainer-dev-data"
    error_message = "The managed table must be active by default."
  }

  assert {
    condition = jsonencode([for f in [aws_lambda_function.api, aws_lambda_function.sweep] : {
      runtime = f.runtime, arch = f.architectures, handler = f.handler, role = f.role,
      tracing = [for t in f.tracing_config : t.mode],
      logs    = [for l in f.logging_config : [l.log_format, l.log_group]],
      }]) == jsonencode([
      { runtime = "provided.al2023", arch = ["arm64"], handler = "bootstrap", role = "arn:aws:iam:::role/api", tracing = ["PassThrough"], logs = [["JSON", "elastic-trainer-dev-api"]] },
      { runtime = "provided.al2023", arch = ["arm64"], handler = "bootstrap", role = "arn:aws:iam:::role/sweep", tracing = ["PassThrough"], logs = [["JSON", "elastic-trainer-dev-sweep"]] },
    ])
    error_message = "Function settings are wrong."
  }

  assert {
    condition = jsonencode(aws_lambda_function.api.environment[0].variables) == jsonencode({
      ACCOUNT_MAC_KEY_ID = "mac-key-id"
      GOOGLE_CLIENT_ID   = "client-id-placeholder"
      MAC_KEY_ID         = "mac-key-id"
      SIGNING_KEY_ID     = "signing-key-id"
      TABLE_NAME         = "elastic-trainer-dev-data"
      TOKEN_AUDIENCE     = "https://api.trainer-dev.elasticninja.com"
      TOKEN_ISSUER       = "https://api.trainer-dev.elasticninja.com"
    })
    error_message = "The api environment is wrong."
  }

  assert {
    condition     = jsonencode(aws_lambda_function.sweep.environment[0].variables) == jsonencode({ TABLE_NAME = "elastic-trainer-dev-data" })
    error_message = "The sweep environment is wrong."
  }

  assert {
    condition     = aws_lambda_function.api.reserved_concurrent_executions == null && aws_lambda_function.sweep.reserved_concurrent_executions == null
    error_message = "Reserved concurrency must be unset by default."
  }

  assert {
    condition = (
      aws_lambda_function.api.filename == "tests/fixtures/api.txt" &&
      aws_lambda_function.sweep.filename == "tests/fixtures/sweep.txt" &&
      aws_lambda_function.api.source_code_hash == filebase64sha256("tests/fixtures/api.txt") &&
      aws_lambda_function.sweep.source_code_hash == filebase64sha256("tests/fixtures/sweep.txt") &&
      aws_lambda_function.api.source_code_hash != aws_lambda_function.sweep.source_code_hash
    )
    error_message = "source_code_hash does not follow the zip contents."
  }

  assert {
    condition = (
      aws_cloudwatch_event_rule.sweep.schedule_expression == "rate(1 day)" &&
      aws_cloudwatch_event_target.sweep.rule == "elastic-trainer-dev-sweep" &&
      aws_cloudwatch_event_target.sweep.arn == "arn:aws:lambda:eu-west-1::function:sweep"
    )
    error_message = "Sweep schedule or target is wrong."
  }

  assert {
    condition = jsonencode([for p in [aws_lambda_permission.api, aws_lambda_permission.sweep] : [p.action, p.principal, p.function_name, p.source_arn]]) == jsonencode([
      ["lambda:InvokeFunction", "apigateway.amazonaws.com", "elastic-trainer-dev-api", "arn:aws:execute-api:eu-west-1::api-id/*"],
      ["lambda:InvokeFunction", "events.amazonaws.com", "elastic-trainer-dev-sweep", "arn:aws:events:eu-west-1::rule/sweep"],
    ])
    error_message = "Lambda permissions are wrong."
  }

  assert {
    condition     = alltrue([for g in [aws_cloudwatch_log_group.api, aws_cloudwatch_log_group.sweep, aws_cloudwatch_log_group.access] : g.retention_in_days == 14])
    error_message = "Log retention must be 14 days."
  }

  assert {
    condition     = length(aws_apigatewayv2_stage.default.access_log_settings) == 0
    error_message = "Access logs must be off by default."
  }

  assert {
    condition = (
      aws_apigatewayv2_api.main.protocol_type == "HTTP" &&
      aws_apigatewayv2_api.main.disable_execute_api_endpoint == false &&
      aws_apigatewayv2_stage.default.name == "$default" &&
      aws_apigatewayv2_route.default.route_key == "$default" &&
      aws_apigatewayv2_route.auth.route_key == "ANY /v1/auth/{proxy+}" &&
      aws_apigatewayv2_route.default.target == "integrations/integration-id" &&
      aws_apigatewayv2_route.auth.target == "integrations/integration-id" &&
      aws_apigatewayv2_integration.api.integration_uri == "arn:aws:apigateway:eu-west-1:lambda:path/api"
    )
    error_message = "API, routes or integration are wrong."
  }

  assert {
    condition = (
      jsonencode([for s in aws_apigatewayv2_stage.default.default_route_settings : [s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([[50, 100]]) &&
      jsonencode([for s in aws_apigatewayv2_stage.default.route_settings : [s.route_key, s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([["ANY /v1/auth/{proxy+}", 5, 10]])
    )
    error_message = "Throttle defaults are wrong."
  }
}

run "alarms_and_budget" {
  command = plan

  assert {
    condition = jsonencode({ for k, a in merge(aws_cloudwatch_metric_alarm.function, {
      "api-5xx"      = aws_cloudwatch_metric_alarm.api_5xx
      "sweep-missed" = aws_cloudwatch_metric_alarm.sweep_missed
      }) : k => [a.namespace, a.metric_name, a.dimensions, a.statistic, a.period, a.evaluation_periods, a.comparison_operator, a.threshold, a.treat_missing_data, a.alarm_actions]
      }) == jsonencode({
      "api-errors"    = ["AWS/Lambda", "Errors", { FunctionName = "elastic-trainer-dev-api" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "api-throttles" = ["AWS/Lambda", "Throttles", { FunctionName = "elastic-trainer-dev-api" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "sweep-errors"  = ["AWS/Lambda", "Errors", { FunctionName = "elastic-trainer-dev-sweep" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "api-5xx"       = ["AWS/ApiGateway", "5xx", { ApiId = "api-id" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "sweep-missed"  = ["AWS/Lambda", "Invocations", { FunctionName = "elastic-trainer-dev-sweep" }, "Sum", 3600, 26, "LessThanThreshold", 1, "breaching", ["arn:aws:sns:eu-west-1::alarms"]]
    })
    error_message = "A metric alarm is wrong."
  }

  assert {
    condition     = aws_cloudwatch_metric_alarm.sweep_missed.datapoints_to_alarm == 26
    error_message = "sweep-missed must need every period."
  }

  assert {
    condition = (
      jsonencode({ for q in aws_cloudwatch_metric_alarm.table_throttles.metric_query : q.id => {
        expression = q.expression
        returns    = q.return_data == true
        metric     = [for m in q.metric : [m.namespace, m.metric_name, m.dimensions, m.stat, m.period]]
        } }) == jsonencode({
        reads  = { expression = null, returns = false, metric = [["AWS/DynamoDB", "ReadThrottleEvents", { TableName = "elastic-trainer-dev-data" }, "Sum", 300]] }
        total  = { expression = "SUM([reads, writes])", returns = true, metric = [] }
        writes = { expression = null, returns = false, metric = [["AWS/DynamoDB", "WriteThrottleEvents", { TableName = "elastic-trainer-dev-data" }, "Sum", 300]] }
      }) &&
      jsonencode(aws_cloudwatch_metric_alarm.table_throttles.alarm_actions) == jsonencode(["arn:aws:sns:eu-west-1::alarms"]) &&
      aws_cloudwatch_metric_alarm.table_throttles.threshold == 1 &&
      aws_cloudwatch_metric_alarm.table_throttles.comparison_operator == "GreaterThanOrEqualToThreshold"
    )
    error_message = "The table throttle alarm is wrong."
  }

  assert {
    condition = aws_sns_topic_policy.alarms.arn == "arn:aws:sns:eu-west-1::alarms" && jsonencode(jsondecode(aws_sns_topic_policy.alarms.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        for s in [
          ["budgets.amazonaws.com", "arn:aws:budgets::ACCOUNT:budget/elastic-trainer-dev-monthly"],
          ["cloudwatch.amazonaws.com", "arn:aws:cloudwatch:eu-west-1:ACCOUNT:alarm:elastic-trainer-dev-*"],
          ] : {
          Effect    = "Allow"
          Principal = { Service = s[0] }
          Action    = "sns:Publish"
          Resource  = "arn:aws:sns:eu-west-1::alarms"
          Condition = {
            StringEquals = { "aws:SourceAccount" = "ACCOUNT" }
            ArnLike      = { "aws:SourceArn" = s[1] }
          }
        }
      ]
    })
    error_message = "The topic policy changed."
  }

  assert {
    condition = nonsensitive(
      aws_sns_topic_subscription.email.topic_arn == "arn:aws:sns:eu-west-1::alarms" &&
      aws_sns_topic_subscription.email.protocol == "email" &&
      aws_sns_topic_subscription.email.endpoint == "owner@example.com"
    )
    error_message = "The email subscription is wrong."
  }

  assert {
    condition = (
      jsonencode([aws_budgets_budget.monthly.budget_type, aws_budgets_budget.monthly.limit_amount, aws_budgets_budget.monthly.limit_unit, aws_budgets_budget.monthly.time_unit]) == jsonencode(["COST", "10", "USD", "MONTHLY"]) &&
      jsonencode([for f in aws_budgets_budget.monthly.cost_filter : [f.name, f.values]]) == jsonencode([["TagKeyValue", ["user:project$elastic-trainer"]]])
    )
    error_message = "The budget amount or filter is wrong."
  }

  assert {
    condition     = alltrue([for n in aws_budgets_budget.monthly.notification : jsonencode(n.subscriber_sns_topic_arns) == jsonencode(["arn:aws:sns:eu-west-1::alarms"])]) && length(aws_budgets_budget.monthly.notification) == 3
    error_message = "Budget notifications must go to the alarm topic."
  }

  assert {
    condition = jsonencode(sort([for n in aws_budgets_budget.monthly.notification :
      "${n.notification_type} ${n.threshold} ${n.threshold_type} ${n.comparison_operator}"])) == jsonencode([
      "ACTUAL 100 PERCENTAGE GREATER_THAN", "ACTUAL 80 PERCENTAGE GREATER_THAN", "FORECASTED 100 PERCENTAGE GREATER_THAN",
    ])
    error_message = "The budget notifications are wrong."
  }
}

run "restored_table" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  assert {
    condition = (
      output.active_table_name == "elastic-trainer-dev-restored" &&
      aws_dynamodb_table.main.name == "elastic-trainer-dev-data" &&
      output.table_name == "elastic-trainer-dev-data" &&
      aws_lambda_function.api.environment[0].variables.TABLE_NAME == "elastic-trainer-dev-restored" &&
      aws_lambda_function.sweep.environment[0].variables.TABLE_NAME == "elastic-trainer-dev-restored"
    )
    error_message = "The functions must use the restored table and the managed table stay as it was."
  }

  assert {
    condition = alltrue([for p in [aws_iam_role_policy.api.policy, aws_iam_role_policy.sweep.policy] :
    jsonencode([for s in jsondecode(p).Statement : s.Resource if s.Sid == "Table"]) == jsonencode(["arn:aws:dynamodb:eu-west-1:ACCOUNT:table/elastic-trainer-dev-restored"])])
    error_message = "Both roles must be limited to the restored table."
  }

  assert {
    condition = jsonencode(flatten([for q in aws_cloudwatch_metric_alarm.table_throttles.metric_query : [for m in q.metric : m.dimensions]])) == jsonencode([
      { TableName = "elastic-trainer-dev-restored" }, { TableName = "elastic-trainer-dev-restored" },
    ])
    error_message = "The throttle alarm must watch the restored table."
  }
}

run "restored_table_wrong_prefix" {
  command = plan

  variables {
    active_table_name = "other-dev-data"
  }

  expect_failures = [var.active_table_name]
}

run "restored_table_wrong_environment" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-prod-data"
  }

  expect_failures = [var.active_table_name]
}

run "restored_table_wildcard" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-*"
  }

  expect_failures = [var.active_table_name]
}

run "options_set" {
  command = plan

  variables {
    access_logs_enabled          = true
    disable_execute_api_endpoint = true
    api_reserved_concurrency     = 0
    sweep_reserved_concurrency   = 0
    default_rate_limit           = 100
    default_burst_limit          = 200
    auth_rate_limit              = 100
    auth_burst_limit             = 200
  }

  assert {
    condition = jsonencode([for l in aws_apigatewayv2_stage.default.access_log_settings : [l.destination_arn, jsondecode(l.format)]]) == jsonencode([[
      "arn:aws:logs:eu-west-1::log-group:access",
      {
        errorCode       = "$context.error.responseType"
        requestId       = "$context.requestId"
        responseLatency = "$context.responseLatency"
        responseLength  = "$context.responseLength"
        routeKey        = "$context.routeKey"
        status          = "$context.status"
      },
    ]])
    error_message = "The access log destination or fields are wrong."
  }

  assert {
    condition     = aws_apigatewayv2_api.main.disable_execute_api_endpoint == true
    error_message = "The default endpoint was not disabled."
  }

  assert {
    condition     = aws_lambda_function.api.reserved_concurrent_executions == 0 && aws_lambda_function.sweep.reserved_concurrent_executions == 0
    error_message = "Reserved concurrency 0 was not passed through."
  }

  assert {
    condition = (
      jsonencode([for s in aws_apigatewayv2_stage.default.default_route_settings : [s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([[100, 200]]) &&
      jsonencode([for s in aws_apigatewayv2_stage.default.route_settings : [s.route_key, s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([["ANY /v1/auth/{proxy+}", 100, 200]])
    )
    error_message = "Throttle limits at the upper bound were not applied."
  }
}

run "throttles_too_low" {
  command = plan

  variables {
    default_rate_limit  = 0
    default_burst_limit = 0
    auth_rate_limit     = 0
    auth_burst_limit    = 0
  }

  expect_failures = [var.default_rate_limit, var.default_burst_limit, var.auth_rate_limit, var.auth_burst_limit]
}

run "throttles_too_high" {
  command = plan

  variables {
    default_rate_limit  = 101
    default_burst_limit = 201
    auth_rate_limit     = 101
    auth_burst_limit    = 201
  }

  expect_failures = [var.default_rate_limit, var.default_burst_limit, var.auth_rate_limit, var.auth_burst_limit]
}

run "copy_wrong_hash_key" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "id"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_wrong_range_key" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "id"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_ttl_off" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = false }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_ttl_wrong_attribute" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "other", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_deletion_protection_off" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = false
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_recovery_off" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = false, recovery_period_in_days = 7 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "copy_wrong_recovery_period" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  override_data {
    target = data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 35 }]
    }
  }

  expect_failures = [data.aws_dynamodb_table.active]
}

run "managed_table_renamed" {
  command = plan

  variables {
    managed_table_name = "elastic-trainer-dev-restored"
  }

  assert {
    condition = (
      aws_dynamodb_table.main.name == "elastic-trainer-dev-restored" &&
      output.table_name == "elastic-trainer-dev-restored" &&
      output.active_table_name == "elastic-trainer-dev-restored" &&
      aws_lambda_function.api.environment[0].variables.TABLE_NAME == "elastic-trainer-dev-restored" &&
      aws_iam_role.api.name == "elastic-trainer-dev-api" &&
      length(data.aws_dynamodb_table.active) == 0
    )
    error_message = "managed_table_name must rename the managed table only."
  }
}

run "managed_table_wrong_prefix" {
  command = plan

  variables {
    managed_table_name = "other-dev-data"
  }

  expect_failures = [var.managed_table_name]
}

run "managed_table_wrong_environment" {
  command = plan

  variables {
    managed_table_name = "elastic-trainer-prod-data"
  }

  expect_failures = [var.managed_table_name]
}

run "managed_table_wildcard" {
  command = plan

  variables {
    managed_table_name = "elastic-trainer-dev-*"
  }

  expect_failures = [var.managed_table_name]
}

run "api_memory_too_small" {
  command = plan

  variables {
    api_memory_size = 255
  }

  expect_failures = [var.api_memory_size]
}

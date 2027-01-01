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
  override_data {
    target = data.aws_secretsmanager_secret.db_app
    values = { arn = "arn:aws:secretsmanager:eu-west-1::secret:db-app" }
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
  alarm_email      = "owner@mail.example"
  # The account id is built, not written out: the repo must hold nothing that looks like one.
  db_cluster_arn = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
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
        "aws_cloudwatch_log_group.api", "aws_cloudwatch_log_group.sweep", "aws_cloudwatch_log_metric_filter.server_errors",
        "aws_cloudwatch_metric_alarm.api_5xx", "aws_cloudwatch_metric_alarm.api_server_errors",
        "aws_cloudwatch_metric_alarm.function", "aws_cloudwatch_metric_alarm.sweep_missed",
        "aws_iam_role.api",
        "aws_iam_role.sweep", "aws_iam_role_policy.api", "aws_iam_role_policy.sweep", "aws_kms_alias.mac",
        "aws_kms_alias.signing", "aws_kms_key.mac", "aws_kms_key.signing", "aws_lambda_function.api",
        "aws_lambda_function.sweep", "aws_lambda_function_event_invoke_config.sweep", "aws_lambda_permission.api", "aws_lambda_permission.sweep",
        "aws_sns_topic.alarms", "aws_sns_topic_policy.alarms", "aws_sns_topic_subscription.email",
      ])
    )
    error_message = "A resource was added or removed."
  }

  assert {
    condition = var.environment == "dev" && (
      sort([for m in regexall("(?m)^\\s*data\\s+\"([^\"]+)\"\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : "${m[0]}.${m[1]}"]) == sort([
        "aws_caller_identity.current", "aws_region.current", "aws_secretsmanager_secret.db_app",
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

  # The database is not Terraform's, a secret version read would put the password in the state, and the
  # owner login is not the service's business.
  assert {
    condition = var.environment == "dev" && (
      length(regexall("aws_dynamodb_|aws_rds_|aws_secretsmanager_secret_version|(?m:^\\s*ephemeral\\s)", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0 &&
      length(regexall("(?i)db[-_]owner|owner[-_]secret|secret[-_]owner", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0 &&
      length(regexall("arn:aws:secretsmanager", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "A database resource, a secret value read, a literal secret ARN or the owner secret is in the module."
  }

  assert {
    condition = var.environment == "dev" && (
      sort([for m in regexall("(?m)^\\s*output\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : m[0]]) == sort([
        "alarm_topic_arn", "api_endpoint", "api_function_name", "api_id", "db_name", "mac_key_id", "origin_lock", "signing_key_id", "stage_id", "sweep_function_name",
      ])
    )
    error_message = "An output was added or removed."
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
      metric_filter   = aws_cloudwatch_log_metric_filter.server_errors.name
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
      alarms          = [aws_cloudwatch_metric_alarm.api_5xx.alarm_name, aws_cloudwatch_metric_alarm.api_server_errors.alarm_name, aws_cloudwatch_metric_alarm.sweep_missed.alarm_name]
      budget          = aws_budgets_budget.monthly.name
      }) == jsonencode({
      api           = "elastic-trainer-dev-api"
      metric_filter = "elastic-trainer-dev-server-errors"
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
      alarms = ["elastic-trainer-dev-api-5xx", "elastic-trainer-dev-api-server-errors", "elastic-trainer-dev-sweep-missed"]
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
      aws_apigatewayv2_api.main.tags, aws_apigatewayv2_stage.default.tags,
      aws_kms_key.signing.tags, aws_kms_key.mac.tags, aws_iam_role.api.tags, aws_iam_role.sweep.tags,
      aws_lambda_function.api.tags, aws_lambda_function.sweep.tags, aws_cloudwatch_event_rule.sweep.tags,
      aws_cloudwatch_log_group.api.tags, aws_cloudwatch_log_group.sweep.tags, aws_cloudwatch_log_group.access.tags,
      aws_sns_topic.alarms.tags, aws_cloudwatch_metric_alarm.api_5xx.tags,
      aws_cloudwatch_metric_alarm.api_server_errors.tags, aws_cloudwatch_metric_alarm.sweep_missed.tags,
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
      aws_apigatewayv2_api.main.name, aws_cloudwatch_log_metric_filter.server_errors.name, aws_kms_key.signing.description,
      aws_kms_key.mac.description, aws_iam_role.api.name, aws_iam_role.sweep.name, aws_iam_role_policy.api.name,
      aws_iam_role_policy.sweep.name, aws_lambda_function.api.function_name, aws_lambda_function.sweep.function_name,
      aws_lambda_permission.api.statement_id, aws_lambda_permission.sweep.statement_id,
      aws_cloudwatch_event_rule.sweep.name, aws_cloudwatch_event_target.sweep.target_id,
      aws_cloudwatch_log_group.api.name, aws_cloudwatch_log_group.sweep.name, aws_cloudwatch_log_group.access.name,
      aws_sns_topic.alarms.name, aws_cloudwatch_metric_alarm.api_5xx.alarm_name,
      aws_cloudwatch_metric_alarm.api_server_errors.alarm_name, aws_cloudwatch_metric_alarm.sweep_missed.alarm_name,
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
      aws_apigatewayv2_api.main.tags, aws_apigatewayv2_stage.default.tags,
      aws_kms_key.signing.tags, aws_kms_key.mac.tags, aws_iam_role.api.tags, aws_iam_role.sweep.tags,
      aws_lambda_function.api.tags, aws_lambda_function.sweep.tags, aws_cloudwatch_event_rule.sweep.tags,
      aws_cloudwatch_log_group.api.tags, aws_cloudwatch_log_group.sweep.tags, aws_cloudwatch_log_group.access.tags,
      aws_sns_topic.alarms.tags, aws_cloudwatch_metric_alarm.api_5xx.tags,
      aws_cloudwatch_metric_alarm.api_server_errors.tags, aws_cloudwatch_metric_alarm.sweep_missed.tags,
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

  assert {
    condition = jsonencode([
      data.aws_secretsmanager_secret.db_app.name, output.db_name,
      aws_lambda_function.api.environment[0].variables.DB_NAME, aws_lambda_function.sweep.environment[0].variables.DB_NAME,
      aws_cloudwatch_log_metric_filter.server_errors.log_group_name,
      aws_cloudwatch_log_metric_filter.server_errors.metric_transformation[0].namespace,
      aws_cloudwatch_metric_alarm.api_server_errors.namespace,
      ]) == jsonencode([
      "elastic-trainer-prod-db-app", "elastic_trainer_prod", "elastic_trainer_prod", "elastic_trainer_prod",
      "elastic-trainer-prod-api", "elastic-trainer-prod", "elastic-trainer-prod",
    ])
    error_message = "The prod secret, database or metric namespace is wrong."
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
          Sid      = "Database"
          Effect   = "Allow"
          Action   = ["rds-data:ExecuteStatement"]
          Resource = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
        },
        { Sid = "DatabaseSecret", Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = "arn:aws:secretsmanager:eu-west-1::secret:db-app" },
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
          Sid      = "Database"
          Effect   = "Allow"
          Action   = ["rds-data:ExecuteStatement"]
          Resource = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
        },
        { Sid = "DatabaseSecret", Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = "arn:aws:secretsmanager:eu-west-1::secret:db-app" },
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

# format() for the fake secret ARN: the secrets check reads a quoted value after a SECRET name as a real one.
run "defaults" {
  command = plan

  assert {
    condition = (
      aws_apigatewayv2_integration.api.payload_format_version == "2.0" &&
      aws_apigatewayv2_integration.api.request_parameters == tomap({ "overwrite:header.x-sent-cookie" = "$request.header.cookie" }) &&
      aws_apigatewayv2_stage.default.name == "$default" && aws_apigatewayv2_stage.default.auto_deploy == true
    )
    error_message = "Payload format or stage is wrong."
  }

  assert {
    condition     = aws_lambda_function.api.timeout == 20 && aws_apigatewayv2_integration.api.timeout_milliseconds == 30000
    error_message = "The api timeout must default to 20 s and the gateway limit be 30000 ms."
  }

  assert {
    condition = (
      alltrue([for f in [aws_lambda_function.api, aws_lambda_function.sweep] : try(length(f.layers), 0) == 0]) &&
      length(aws_apigatewayv2_api.main.cors_configuration) == 0
    )
    error_message = "Layers or CORS must not be configured."
  }

  assert {
    condition     = aws_lambda_function.api.memory_size == 256
    error_message = "The api must have 256 MB."
  }

  assert {
    condition     = data.aws_secretsmanager_secret.db_app.name == "elastic-trainer-dev-db-app" && output.db_name == "elastic_trainer_dev"
    error_message = "The app secret or the default database is wrong."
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
      DB_CLUSTER_ARN     = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
      DB_NAME            = "elastic_trainer_dev"
      DB_SECRET_ARN      = format("arn:aws:secretsmanager:eu-west-1::%s", "secret:db-app")
      GOOGLE_CLIENT_ID   = "client-id-placeholder"
      MAC_KEY_ID         = "mac-key-id"
      SIGNING_KEY_ID     = "signing-key-id"
      TOKEN_AUDIENCE     = "https://api.trainer-dev.elasticninja.com"
      TOKEN_ISSUER       = "https://api.trainer-dev.elasticninja.com"
    })
    error_message = "The api environment is wrong."
  }

  assert {
    condition = jsonencode(aws_lambda_function.sweep.environment[0].variables) == jsonencode({
      DB_CLUSTER_ARN = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
      DB_NAME        = "elastic_trainer_dev"
      DB_SECRET_ARN  = format("arn:aws:secretsmanager:eu-west-1::%s", "secret:db-app")
    })
    error_message = "The sweep environment is wrong."
  }

  assert {
    condition     = aws_lambda_function.api.reserved_concurrent_executions == 10 && aws_lambda_function.sweep.reserved_concurrent_executions == 1
    error_message = "Reserved concurrency must be 10 and 1 by default."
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
    condition = (
      aws_lambda_function_event_invoke_config.sweep.function_name == "elastic-trainer-dev-sweep" &&
      aws_lambda_function_event_invoke_config.sweep.maximum_retry_attempts == 0
    )
    error_message = "A failed sweep must not be repeated."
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
      jsonencode({ for k, r in aws_apigatewayv2_route.auth : k => r.route_key }) == jsonencode(merge({ for p in ["google", "logout", "nonce", "refresh"] : p => "POST /v1/auth/${p}" }, { web = "POST /v1/web/session" })) &&
      aws_apigatewayv2_route.default.target == "integrations/integration-id" &&
      alltrue([for r in aws_apigatewayv2_route.auth : r.target == "integrations/integration-id" && r.api_id == "api-id"]) &&
      aws_apigatewayv2_integration.api.integration_uri == "arn:aws:apigateway:eu-west-1:lambda:path/api"
    )
    error_message = "API, routes or integration are wrong."
  }

  assert {
    condition = (
      jsonencode([for s in aws_apigatewayv2_stage.default.default_route_settings : [s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([[50, 100]]) &&
      jsonencode([for s in aws_apigatewayv2_stage.default.route_settings : [s.route_key, s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([for p in ["auth/google", "auth/logout", "auth/nonce", "auth/refresh", "web/session"] : ["POST /v1/${p}", 5, 10]])
    )
    error_message = "Throttle defaults are wrong."
  }
}

run "alarms_and_budget" {
  command = plan

  assert {
    condition = jsonencode({ for k, a in merge(aws_cloudwatch_metric_alarm.function, {
      "api-5xx"           = aws_cloudwatch_metric_alarm.api_5xx
      "api-server-errors" = aws_cloudwatch_metric_alarm.api_server_errors
      "sweep-missed"      = aws_cloudwatch_metric_alarm.sweep_missed
      }) : k => [a.namespace, a.metric_name, a.dimensions, a.statistic, a.period, a.evaluation_periods, a.comparison_operator, a.threshold, a.treat_missing_data, a.alarm_actions]
      }) == jsonencode({
      "api-errors"        = ["AWS/Lambda", "Errors", { FunctionName = "elastic-trainer-dev-api" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "api-throttles"     = ["AWS/Lambda", "Throttles", { FunctionName = "elastic-trainer-dev-api" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "sweep-errors"      = ["AWS/Lambda", "Errors", { FunctionName = "elastic-trainer-dev-sweep" }, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "api-5xx"           = ["AWS/ApiGateway", "5xx", { ApiId = "api-id" }, "Sum", 300, 6, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "api-server-errors" = ["elastic-trainer-dev", "server-errors", null, "Sum", 300, 1, "GreaterThanOrEqualToThreshold", 1, "notBreaching", ["arn:aws:sns:eu-west-1::alarms"]]
      "sweep-missed"      = ["AWS/Lambda", "Invocations", { FunctionName = "elastic-trainer-dev-sweep" }, "Sum", 3600, 26, "LessThanThreshold", 1, "breaching", ["arn:aws:sns:eu-west-1::alarms"]]
    })
    error_message = "A metric alarm is wrong."
  }

  assert {
    condition     = aws_cloudwatch_metric_alarm.sweep_missed.datapoints_to_alarm == 26
    error_message = "sweep-missed must need every period."
  }

  assert {
    condition     = aws_cloudwatch_metric_alarm.api_5xx.datapoints_to_alarm == 6
    error_message = "api-5xx must need all six periods."
  }

  # The only 503 left out is one whose cause names a resuming database.
  assert {
    condition = jsonencode({
      name      = aws_cloudwatch_log_metric_filter.server_errors.name
      log_group = aws_cloudwatch_log_metric_filter.server_errors.log_group_name
      pattern   = aws_cloudwatch_log_metric_filter.server_errors.pattern
      metrics = [for m in aws_cloudwatch_log_metric_filter.server_errors.metric_transformation :
      [m.namespace, m.name, m.value]]
      }) == jsonencode({
      name      = "elastic-trainer-dev-server-errors"
      log_group = "elastic-trainer-dev-api"
      pattern   = "{ $.status >= 500 && ($.status != 503 || $.cause != \"*DatabaseResumingException*\") }"
      metrics   = [["elastic-trainer-dev", "server-errors", "1"]]
    })
    error_message = "The server error metric filter is wrong."
  }

  # The alarm names no dimensions, so a dimension on the filter would leave it with no data.
  assert {
    condition     = aws_cloudwatch_log_metric_filter.server_errors.metric_transformation[0].dimensions == null
    error_message = "The metric filter must have no dimensions."
  }

  # WARN would drop the request lines the filter reads. A plan cannot show an unset value, so read the source.
  assert {
    condition     = var.environment == "dev" && length(regexall("\\bapplication_log_level\\s*=", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    error_message = "application_log_level must not be set."
  }

  assert {
    condition = aws_sns_topic_policy.alarms.arn == "arn:aws:sns:eu-west-1::alarms" && jsonencode(jsondecode(aws_sns_topic_policy.alarms.policy)) == jsonencode({
      Version = "2012-10-17"
      Statement = [
        for s in [
          ["budgets.amazonaws.com", "arn:aws:budgets::ACCOUNT:budget/elastic-trainer-dev-monthly", "budgets"],
          ["cloudwatch.amazonaws.com", "arn:aws:cloudwatch:eu-west-1:ACCOUNT:alarm:elastic-trainer-dev-*", "cloudwatch"],
          ] : {
          Sid       = s[2]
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
      aws_sns_topic_subscription.email.endpoint == "owner@mail.example"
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
    condition     = output.alarm_topic_arn == "arn:aws:sns:eu-west-1::alarms"
    error_message = "The alarm_topic_arn output must be the alarm topic."
  }

  assert {
    condition = jsonencode(sort([for n in aws_budgets_budget.monthly.notification :
      "${n.notification_type} ${n.threshold} ${n.threshold_type} ${n.comparison_operator}"])) == jsonencode([
      "ACTUAL 100 PERCENTAGE GREATER_THAN", "ACTUAL 80 PERCENTAGE GREATER_THAN", "FORECASTED 100 PERCENTAGE GREATER_THAN",
    ])
    error_message = "The budget notifications are wrong."
  }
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
      jsonencode([for s in aws_apigatewayv2_stage.default.route_settings : [s.route_key, s.throttling_rate_limit, s.throttling_burst_limit]]) == jsonencode([for p in ["auth/google", "auth/logout", "auth/nonce", "auth/refresh", "web/session"] : ["POST /v1/${p}", 100, 200]])
    )
    error_message = "Throttle limits at the upper bound were not applied."
  }
}

run "concurrency_highest" {
  command = plan

  variables {
    api_reserved_concurrency   = 100
    sweep_reserved_concurrency = 5
  }

  assert {
    condition     = aws_lambda_function.api.reserved_concurrent_executions == 100 && aws_lambda_function.sweep.reserved_concurrent_executions == 5
    error_message = "Reserved concurrency at the upper bound was not applied."
  }
}

run "concurrency_null" {
  command = plan

  variables {
    api_reserved_concurrency   = null
    sweep_reserved_concurrency = null
  }

  assert {
    condition     = aws_lambda_function.api.reserved_concurrent_executions == 10 && aws_lambda_function.sweep.reserved_concurrent_executions == 1
    error_message = "A null must mean the default, not no limit."
  }
}

run "concurrency_too_low" {
  command = plan

  variables {
    api_reserved_concurrency   = -1
    sweep_reserved_concurrency = -1
  }

  expect_failures = [var.api_reserved_concurrency, var.sweep_reserved_concurrency]
}

run "concurrency_too_high" {
  command = plan

  variables {
    api_reserved_concurrency   = 101
    sweep_reserved_concurrency = 6
  }

  expect_failures = [var.api_reserved_concurrency, var.sweep_reserved_concurrency]
}

run "concurrency_not_whole" {
  command = plan

  variables {
    api_reserved_concurrency   = 1.5
    sweep_reserved_concurrency = 1.5
  }

  expect_failures = [var.api_reserved_concurrency, var.sweep_reserved_concurrency]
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

run "db_name_with_suffix" {
  command = plan

  variables {
    db_name = "elastic_trainer_dev_restored_2"
  }

  assert {
    condition = jsonencode([
      output.db_name, aws_lambda_function.api.environment[0].variables.DB_NAME,
      aws_lambda_function.sweep.environment[0].variables.DB_NAME,
    ]) == jsonencode(["elastic_trainer_dev_restored_2", "elastic_trainer_dev_restored_2", "elastic_trainer_dev_restored_2"])
    error_message = "Both functions must use the named database."
  }
}

run "db_name_prod_with_suffix" {
  command = plan

  variables {
    environment = "prod"
    db_name     = "elastic_trainer_prod_restored"
  }

  assert {
    condition     = output.db_name == "elastic_trainer_prod_restored"
    error_message = "A prod suffix must be accepted."
  }
}

run "db_name_other_environment" {
  command = plan

  variables {
    db_name = "elastic_trainer_prod"
  }

  expect_failures = [var.db_name]
}

run "db_name_longer_environment" {
  command = plan

  variables {
    db_name = "elastic_trainer_devx"
  }

  expect_failures = [var.db_name]
}

run "db_name_unrelated" {
  command = plan

  variables {
    db_name = "postgres"
  }

  expect_failures = [var.db_name]
}

run "db_name_uppercase" {
  command = plan

  variables {
    db_name = "elastic_trainer_dev_A"
  }

  expect_failures = [var.db_name]
}

run "db_name_quote" {
  command = plan

  variables {
    db_name = "elastic_trainer_dev_a\"b"
  }

  expect_failures = [var.db_name]
}

run "db_name_hyphen" {
  command = plan

  variables {
    db_name = "elastic_trainer_dev_a-b"
  }

  expect_failures = [var.db_name]
}

run "db_cluster_arn_wildcard" {
  command = plan

  variables {
    db_cluster_arn = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:*"
  }

  expect_failures = [var.db_cluster_arn]
}

run "db_cluster_arn_partial_wildcard" {
  command = plan

  variables {
    db_cluster_arn = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-*"
  }

  expect_failures = [var.db_cluster_arn]
}

run "db_cluster_arn_wrong_service" {
  command = plan

  variables {
    db_cluster_arn = "arn:aws:dynamodb:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
  }

  expect_failures = [var.db_cluster_arn]
}

run "db_cluster_arn_wrong_region" {
  command = plan

  variables {
    db_cluster_arn = "arn:aws:rds:us-east-1:${format("%012d", 0)}:cluster:example-cluster"
  }

  expect_failures = [var.db_cluster_arn]
}

run "db_cluster_arn_placeholder" {
  command = plan

  variables {
    db_cluster_arn = "REPLACE_WITH_DB_CLUSTER_ARN"
  }

  expect_failures = [var.db_cluster_arn]
}

run "api_timeout_bounds_low" {
  command = plan

  variables {
    api_timeout = 1
  }

  assert {
    condition     = aws_lambda_function.api.timeout == 1
    error_message = "1 s must be accepted."
  }
}

run "api_timeout_bounds_high" {
  command = plan

  variables {
    api_timeout = 29
  }

  assert {
    condition     = aws_lambda_function.api.timeout == 29
    error_message = "29 s must be accepted."
  }
}

run "api_timeout_zero" {
  command = plan

  variables {
    api_timeout = 0
  }

  expect_failures = [var.api_timeout]
}

run "api_timeout_at_gateway_limit" {
  command = plan

  variables {
    api_timeout = 30
  }

  expect_failures = [var.api_timeout]
}

run "api_memory_too_small" {
  command = plan

  variables {
    api_memory_size = 255
  }

  expect_failures = [var.api_memory_size]
}

run "sweep_timeout_bounds_low" {
  command = plan

  variables {
    sweep_timeout = 1
  }

  assert {
    condition     = aws_lambda_function.sweep.timeout == 1
    error_message = "1 s must be accepted."
  }
}

run "sweep_timeout_bounds_high" {
  command = plan

  variables {
    sweep_timeout = 300
  }

  assert {
    condition     = aws_lambda_function.sweep.timeout == 300
    error_message = "300 s must be accepted."
  }
}

run "sweep_timeout_zero" {
  command = plan

  variables {
    sweep_timeout = 0
  }

  expect_failures = [var.sweep_timeout]
}

run "sweep_timeout_above_stop_wait" {
  command = plan

  variables {
    sweep_timeout = 301
  }

  expect_failures = [var.sweep_timeout]
}

run "alarm_email_placeholder" {
  command = plan

  variables {
    alarm_email = "owner@example.com"
  }

  expect_failures = [var.alarm_email]
}

run "alarm_email_two_addresses" {
  command = plan

  variables {
    alarm_email = "owner@mail.example,other@mail.example"
  }

  expect_failures = [var.alarm_email]
}

run "wrong_region" {
  command = plan

  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-2" }
  }

  expect_failures = [aws_kms_key.mac]
}

run "origin_lock" {
  command = plan

  variables {
    origin_lock_mode = "enforce"
    origin_secrets   = ["first", "second"]
  }

  assert {
    condition = jsonencode({ for k, v in nonsensitive(aws_lambda_function.api.environment[0].variables) : k => nonsensitive(v) if startswith(k, "ORIGIN_") }) == jsonencode({
      ORIGIN_LOCK_MODE            = "enforce"
      ORIGIN_SECRET               = "first"
      ORIGIN_SECRET_ALSO_ACCEPTED = "second"
    })
    error_message = "The origin lock's settings are wrong."
  }

  assert {
    condition     = length([for k in keys(nonsensitive(aws_lambda_function.sweep.environment[0].variables)) : k if startswith(k, "ORIGIN_")]) == 0
    error_message = "The sweep must not get the origin secret."
  }
}

run "origin_lock_one_secret" {
  command = plan

  variables {
    origin_lock_mode = "log"
    origin_secrets   = ["first"]
  }

  assert {
    condition = jsonencode({ for k, v in nonsensitive(aws_lambda_function.api.environment[0].variables) : k => nonsensitive(v) if startswith(k, "ORIGIN_") }) == jsonencode({
      ORIGIN_LOCK_MODE = "log"
      ORIGIN_SECRET    = "first"
    })
    error_message = "The origin lock's settings are wrong."
  }
}

# Creating the secret must not touch the function.
run "origin_lock_off_with_a_secret" {
  command = plan

  variables {
    origin_secrets = ["first"]
  }

  assert {
    condition     = length([for k in keys(aws_lambda_function.api.environment[0].variables) : k if startswith(k, "ORIGIN_")]) == 0
    error_message = "While the lock is off the function must get no setting for it."
  }
}

run "origin_lock_without_a_secret" {
  command = plan

  variables {
    origin_lock_mode = "enforce"
  }

  expect_failures = [var.origin_secrets]
}

run "origin_lock_unknown_mode" {
  command = plan

  variables {
    origin_lock_mode = "on"
    origin_secrets   = ["first"]
  }

  expect_failures = [var.origin_lock_mode]
}

run "web_origin" {
  command = plan

  variables {
    web_origin = "https://site.example.org"
  }

  assert {
    condition = (
      aws_lambda_function.api.environment[0].variables["WEB_ORIGIN"] == "https://site.example.org" &&
      length(aws_lambda_function.api.environment[0].variables) == 10 &&
      !contains(keys(aws_lambda_function.sweep.environment[0].variables), "WEB_ORIGIN")
    )
    error_message = "Only the API function must get the website's origin, next to its other settings."
  }
}

run "web_origin_with_a_path" {
  command = plan

  variables {
    web_origin = "https://site.example.org/"
  }

  expect_failures = [var.web_origin]
}

run "web_origin_without_https" {
  command = plan

  variables {
    web_origin = "http://site.example.org"
  }

  expect_failures = [var.web_origin]
}

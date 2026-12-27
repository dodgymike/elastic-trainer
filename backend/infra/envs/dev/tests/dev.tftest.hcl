mock_provider "aws" {
  override_during = plan

  override_resource {
    target = module.service.aws_apigatewayv2_api.main
    values = { id = "api-id", api_endpoint = "https://endpoint.example.com", execution_arn = "arn:aws:execute-api:eu-west-1::api-id" }
  }
  override_resource {
    target = module.service.aws_apigatewayv2_stage.default
    values = { id = "stage-id" }
  }
  override_resource {
    target = module.service.aws_kms_key.signing
    values = { arn = "arn:aws:kms:eu-west-1::key/signing", key_id = "signing-key-id" }
  }
  override_resource {
    target = module.service.aws_kms_key.mac
    values = { arn = "arn:aws:kms:eu-west-1::key/mac", key_id = "mac-key-id" }
  }
  override_resource {
    target = module.service.aws_sns_topic.alarms
    values = { arn = "arn:aws:sns:eu-west-1::alarms" }
  }
  override_data {
    target = module.service.data.aws_dynamodb_table.active
    values = {
      hash_key                    = "pk"
      range_key                   = "sk"
      deletion_protection_enabled = true
      ttl                         = [{ attribute_name = "expiresAt", enabled = true }]
      point_in_time_recovery      = [{ enabled = true, recovery_period_in_days = 7 }]
    }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam:::role/mock" }
  }
  mock_resource "aws_cloudwatch_event_rule" {
    defaults = { arn = "arn:aws:events:eu-west-1::rule/mock" }
  }
  mock_resource "aws_lambda_function" {
    defaults = { arn = "arn:aws:lambda:eu-west-1::function:mock", invoke_arn = "arn:aws:apigateway:eu-west-1:lambda:path/mock" }
  }
}

variables {
  # Built, not written out: the repo must hold nothing that looks like an account id.
  aws_account_id   = format("%012d", 0)
  api_zip_path     = "../../modules/service/tests/fixtures/api.txt"
  sweep_zip_path   = "../../modules/service/tests/fixtures/sweep.txt"
  google_client_id = "client-id-placeholder"
  alarm_email      = "owner@example.com"
}

run "dev_environment_and_outputs" {
  command = plan

  assert {
    condition = jsonencode({
      api_id              = output.api_id
      stage_id            = output.stage_id
      api_endpoint        = output.api_endpoint
      table_name          = output.table_name
      active_table_name   = output.active_table_name
      api_function_name   = output.api_function_name
      sweep_function_name = output.sweep_function_name
      signing_key_id      = output.signing_key_id
      mac_key_id          = output.mac_key_id
      }) == jsonencode({
      api_id              = "api-id"
      stage_id            = "stage-id"
      api_endpoint        = "https://endpoint.example.com"
      table_name          = "elastic-trainer-dev-data"
      active_table_name   = "elastic-trainer-dev-data"
      api_function_name   = "elastic-trainer-dev-api"
      sweep_function_name = "elastic-trainer-dev-sweep"
      signing_key_id      = "signing-key-id"
      mac_key_id          = "mac-key-id"
    })
    error_message = "An output is wrong or the environment is not dev."
  }

  # A mocked provider ignores its configuration and a root test cannot see module inputs, so read the source.
  # Terraform requires each assert to name an object, hence var.aws_account_id.
  assert {
    condition = var.aws_account_id != "" && (
      length(regexall("(?m)^\\s*allowed_account_ids\\s*=\\s*\\[var\\.aws_account_id\\]\\s*$", file("main.tf"))) == 1 &&
      length(regexall("(?m)^\\s*region\\s*=\\s*\"eu-west-1\"\\s*$", file("main.tf"))) == 1 &&
      length(regexall("(?m)^\\s*((resource|data)\\s+\"|default_tags\\b)", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "Provider guard or region missing, or the environment declares resources, data sources or default tags."
  }

  assert {
    condition = var.aws_account_id != "" && jsonencode({ for m in regexall("(?m)^  (\\w+)\\s*=\\s*var\\.(\\w+)\\s*$", regex("(?ms)^module \"service\" \\{.*?^\\}", file("main.tf"))) : m[0] => m[1] }) == jsonencode({
      for n in [
        "access_logs_enabled", "active_table_name", "alarm_email", "api_reserved_concurrency", "api_zip_path",
        "disable_execute_api_endpoint", "google_client_id", "managed_table_name", "sweep_reserved_concurrency", "sweep_zip_path",
      ] : n => n
    })
    error_message = "A variable is not passed to the module under its own name."
  }

  assert {
    condition = var.aws_account_id != "" && (
      length(regexall("(?m)^\\s*provider\\s+\"", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 1 &&
      length(regexall("(?m)^\\s*module\\s+\"", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 1 &&
      length(fileset(".", "*.tf.json")) == 0
    )
    error_message = "The environment must have one provider, one module and no JSON config."
  }

  assert {
    condition = var.aws_account_id != "" && alltrue([for k in ["encrypt", "use_lockfile"] :
    length(regexall("(?m)^\\s*${k}\\s*=\\s*true\\s*$", regex("(?ms)^  backend \"s3\" \\{.*?^  \\}", file("versions.tf")))) == 1])
    error_message = "The backend must encrypt the state and lock it."
  }
}

run "restored_table_is_passed_on" {
  command = plan

  variables {
    active_table_name = "elastic-trainer-dev-restored"
  }

  assert {
    condition     = output.active_table_name == "elastic-trainer-dev-restored" && output.table_name == "elastic-trainer-dev-data"
    error_message = "active_table_name did not reach the module."
  }
}

run "managed_table_name_is_passed_on" {
  command = plan

  variables {
    managed_table_name = "elastic-trainer-dev-restored"
  }

  assert {
    condition     = output.table_name == "elastic-trainer-dev-restored"
    error_message = "managed_table_name did not reach the module."
  }
}

run "account_id_too_short" {
  command = plan

  variables {
    aws_account_id = format("%011d", 0)
  }

  expect_failures = [var.aws_account_id]
}

run "account_id_not_digits" {
  command = plan

  variables {
    aws_account_id = "REPLACE_WITH_ACCOUNT_ID"
  }

  expect_failures = [var.aws_account_id]
}

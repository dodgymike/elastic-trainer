mock_provider "aws" {
  override_during = plan

  override_resource {
    target = module.service.aws_apigatewayv2_api.main
    values = { id = "api-id", api_endpoint = "https://apitest.execute-api.eu-west-1.amazonaws.com", execution_arn = "arn:aws:execute-api:eu-west-1::api-id" }
  }
  override_resource {
    target = module.service.aws_apigatewayv2_stage.default
    values = { id = "$default" }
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
    target = module.service.data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_data {
    target = module.domain.data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_resource {
    target = module.domain.aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.elasticninja.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.elasticninja.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }
  override_resource {
    target = module.domain.aws_apigatewayv2_domain_name.api
    values = {
      id                        = "domain-id"
      domain_name_configuration = { target_domain_name = "d-target.execute-api.eu-west-1.amazonaws.com" }
    }
  }
  override_data {
    target = module.service.data.aws_secretsmanager_secret.db_app
    values = { arn = "arn:aws:secretsmanager:eu-west-1::secret:db-app" }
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

mock_provider "cloudflare" {
  override_during = plan
}

mock_provider "random" {}

variables {
  # Built, not written out: the repo must hold nothing that looks like an account id.
  aws_account_id   = format("%012d", 0)
  api_zip_path     = "../../modules/service/tests/fixtures/api.txt"
  sweep_zip_path   = "../../modules/service/tests/fixtures/sweep.txt"
  google_client_id = "fake-client-id.apps.googleusercontent.com"
  alarm_email      = "owner@mail.example"
  db_cluster_arn   = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
}

run "dev_environment_and_outputs" {
  command = plan

  assert {
    condition = jsonencode({
      api_id              = output.api_id
      stage_id            = output.stage_id
      api_endpoint        = output.api_endpoint
      db_name             = output.db_name
      api_function_name   = output.api_function_name
      sweep_function_name = output.sweep_function_name
      signing_key_id      = output.signing_key_id
      mac_key_id          = output.mac_key_id
      }) == jsonencode({
      api_id              = "api-id"
      stage_id            = "$default"
      api_endpoint        = "https://apitest.execute-api.eu-west-1.amazonaws.com"
      db_name             = "elastic_trainer_dev"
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
        "access_logs_enabled", "alarm_email", "api_reserved_concurrency", "api_zip_path", "db_cluster_arn", "db_name",
        "disable_execute_api_endpoint", "google_client_id", "origin_lock_mode", "sweep_reserved_concurrency", "sweep_zip_path",
        "web_origin",
      ] : n => n
    })
    error_message = "A variable is not passed to the module under its own name."
  }

  assert {
    condition = var.aws_account_id != "" && (
      length(regexall("(?m)^\\s*provider\\s+\"", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 2 &&
      length(regexall("(?m)^provider \"cloudflare\" \\{\\}$", file("main.tf"))) == 1 &&
      length(regexall("(?m)^\\s*module\\s+\"", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 3 &&
      length(fileset(".", "*.tf.json")) == 0
    )
    error_message = "The environment must have two providers (Cloudflare empty), three modules and no JSON config."
  }

  assert {
    condition = var.aws_account_id != "" && (
      sort([for m in regexall("(?m)^\\s*output\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : m[0]]) == sort([
        "api_endpoint", "api_function_name", "api_id", "db_name", "edge_domain_name", "mac_key_id", "signing_key_id", "stage_id", "sweep_function_name",
      ])
    )
    error_message = "An output was added or removed."
  }

  # Nor may the origin secrets.
  assert {
    condition     = var.aws_account_id != "" && length(regexall("origin_secret", file("outputs.tf"))) == 0
    error_message = "The environment must not output an origin secret."
  }

  # The topic ARN holds the account id, so no output here may carry it, under any name.
  assert {
    condition     = var.aws_account_id != "" && length(regexall("alarm_topic_arn", join("\n", flatten([for f in fileset(".", "*.tf") : regexall("(?ms)^output .*?^\\}", file(f))])))) == 0
    error_message = "The environment must not output the alarm topic ARN."
  }

  assert {
    condition = var.aws_account_id != "" && alltrue([for k in ["encrypt", "use_lockfile"] :
    length(regexall("(?m)^\\s*${k}\\s*=\\s*true\\s*$", regex("(?ms)^  backend \"s3\" \\{.*?^  \\}", file("versions.tf")))) == 1])
    error_message = "The backend must encrypt the state and lock it."
  }

  # A failed root validation would print the tfvars line that holds the address.
  assert {
    condition     = var.aws_account_id != "" && length(regexall("\\bvalidation\\b", regex("(?ms)^variable \"alarm_email\" \\{.*?^\\}", file("variables.tf")))) == 0
    error_message = "The root alarm_email variable must have no validation; the module has it."
  }
}

# A root test cannot see module inputs or resources, so read the source.
run "domain_module_inputs" {
  command = plan

  variables {
    custom_domain_enabled = true
  }

  assert {
    condition = var.aws_account_id != "" && jsonencode({ for m in regexall("(?m)^  (\\w+)\\s*=\\s*(\\S.*?)\\s*$", regex("(?ms)^module \"domain\" \\{.*?^\\}", file("main.tf"))) : m[0] => trim(m[1], "\"") }) == jsonencode({
      alarm_topic_arn        = "module.service.alarm_topic_arn"
      api_id                 = "module.service.api_id"
      custom_domain_enabled  = "var.custom_domain_enabled"
      edge_dns_enabled       = "var.edge_api_dns_enabled"
      edge_target            = "var.edge_enabled ? module.edge[0].distribution_domain_name : null"
      edge_validation_option = "var.edge_enabled ? module.edge[0].api_validation_option : null"
      environment            = "dev"
      hostname               = "api.trainer-dev.elasticninja.com"
      project                = "elastic-trainer"
      source                 = "../../modules/domain"
      stage_name             = "module.service.stage_id"
      zone_name              = "elasticninja.com"
    })
    error_message = "The domain module's inputs are wrong."
  }

  assert {
    condition     = var.aws_account_id != "" && can(regex("(?ms)^variable \"custom_domain_enabled\" \\{[^}]*default = false", file("variables.tf")))
    error_message = "The custom domain must be off by default."
  }
}

run "db_name_is_passed_on" {
  command = plan

  variables {
    db_name = "elastic_trainer_dev_restored"
  }

  assert {
    condition     = output.db_name == "elastic_trainer_dev_restored"
    error_message = "db_name did not reach the module."
  }
}

run "db_cluster_arn_of_another_account" {
  command = plan

  variables {
    db_cluster_arn = "arn:aws:rds:eu-west-1:${format("%012d", 1)}:cluster:example-cluster"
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

run "account_id_too_short" {
  command = plan

  variables {
    aws_account_id = format("%011d", 0)
    db_cluster_arn = "arn:aws:rds:eu-west-1:${format("%011d", 0)}:cluster:example-cluster"
  }

  expect_failures = [var.aws_account_id]
}

run "account_id_not_digits" {
  command = plan

  variables {
    aws_account_id = "REPLACE_WITH_ACCOUNT_ID"
    db_cluster_arn = "arn:aws:rds:eu-west-1:REPLACE_WITH_ACCOUNT_ID:cluster:example-cluster"
  }

  expect_failures = [var.aws_account_id]
}

run "google_client_id_placeholder" {
  command = plan

  variables {
    google_client_id = "REPLACE_WITH_WEB_CLIENT_ID"
  }

  expect_failures = [var.google_client_id]
}

run "concurrency_defaults" {
  command = plan

  assert {
    condition     = var.api_reserved_concurrency == 10 && var.sweep_reserved_concurrency == 1
    error_message = "Reserved concurrency must be 10 and 1 by default."
  }
}

run "concurrency_stopped" {
  command = plan

  variables {
    api_reserved_concurrency   = 0
    sweep_reserved_concurrency = 0
  }

  assert {
    condition     = var.api_reserved_concurrency == 0 && var.sweep_reserved_concurrency == 0
    error_message = "0 must be accepted."
  }
}

run "concurrency_null" {
  command = plan

  variables {
    api_reserved_concurrency   = null
    sweep_reserved_concurrency = null
  }

  assert {
    condition     = var.api_reserved_concurrency == 10 && var.sweep_reserved_concurrency == 1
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

# The steps themselves are in edge_steps.tftest.hcl.
run "edge_is_off_by_default" {
  command = plan

  assert {
    condition = (
      length(module.edge) == 0 && output.edge_domain_name == null && !var.edge_enabled && !var.edge_api_dns_enabled &&
      var.origin_lock_mode == "off" && module.domain.certificate_arn == "arn:aws:acm:eu-west-1::certificate/test"
    )
    error_message = "CloudFront must be off by default."
  }

  assert {
    condition = var.aws_account_id != "" && jsonencode({ for m in regexall("(?m)^  (\\w+)\\s*=\\s*(\\S.*?)\\s*$", regex("(?ms)^module \"edge\" \\{.*?^\\}", file("main.tf"))) : m[0] => trim(m[1], "\"") }) == jsonencode(merge({ for n in ["origin_secret_also_accepted", "origin_secret_version"] : n => "var.${n}" }, {
      api_endpoint        = "module.service.api_endpoint"
      api_hostname        = "api.trainer-dev.elasticninja.com"
      api_validation_fqdn = "module.domain.validation_fqdn"
      count               = "var.edge_enabled ? 1 : 0"
      environment         = "dev"
      project             = "elastic-trainer"
      request_limit       = "var.edge_request_limit"
      site_hostname       = "trainer.elasticninja.com"
      source              = "../../modules/edge"
      zone_id             = "module.domain.zone_id"
      zone_name           = "elasticninja.com"
    }))
    error_message = "The edge module's inputs are wrong."
  }
}

run "edge_needs_the_default_address" {
  command = plan

  variables {
    edge_enabled                 = true
    disable_execute_api_endpoint = true
  }

  expect_failures = [var.edge_enabled]
}

run "edge_dns_needs_cloudfront" {
  command = plan

  variables {
    edge_api_dns_enabled = true
  }

  expect_failures = [var.edge_api_dns_enabled]
}

run "lock_needs_cloudfront" {
  command = plan

  variables {
    origin_lock_mode = "log"
  }

  expect_failures = [var.origin_lock_mode]
}

run "enforce_needs_the_dns_switch" {
  command = plan

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    origin_lock_mode      = "enforce"
  }

  expect_failures = [var.origin_lock_mode]
}

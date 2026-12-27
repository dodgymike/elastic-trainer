# Mocks cannot plan the ephemeral password, so these runs compare the module's source, block by block.
mock_provider "aws" {}

run "source" {
  command = plan

  module {
    source = "./tests/source"
  }

  variables {
    dir = "."
  }

  assert {
    condition     = output.rest == "" && output.json_files == 0
    error_message = "There is Terraform outside the checked blocks."
  }

  # No data source, no managed random_password, no child module.
  assert {
    condition = jsonencode(sort(keys(output.blocks))) == jsonencode(sort([
      "terraform", "locals",
      "resource aws_secretsmanager_secret db",
      "ephemeral aws_secretsmanager_random_password db",
      "resource aws_secretsmanager_secret_version db",
      "variable environment", "variable owner_password_version", "variable app_password_version",
      "output owner_secret_name", "output app_secret_name",
    ]))
    error_message = "A block was added or removed."
  }

  assert {
    condition     = output.blocks["terraform"] == "required_version = \"~> 1.15\" required_providers { aws = { source = \"hashicorp/aws\" version = \"~> 6.75\" } }"
    error_message = "The required versions changed."
  }

  assert {
    condition     = output.blocks["locals"] == "project = \"elastic-trainer\" logins = toset([\"owner\", \"app\"]) password_versions = { owner = var.owner_password_version app = var.app_password_version }"
    error_message = "The logins or their version variables changed."
  }

  # Exact names, 30-day window, both tags, prevent_destroy.
  assert {
    condition     = output.blocks["resource aws_secretsmanager_secret db"] == "for_each = local.logins name = \"$${local.project}-$${var.environment}-db-$${each.key}\" recovery_window_in_days = 30 tags = { project = local.project environment = var.environment } lifecycle { prevent_destroy = true }"
    error_message = "A secret's name, recovery window, tags or prevent_destroy changed."
  }

  assert {
    condition     = output.blocks["ephemeral aws_secretsmanager_random_password db"] == "for_each = local.logins password_length = 40 exclude_punctuation = true"
    error_message = "The password generation changed."
  }

  # Write-only value and exact usernames; no secret_string, and no ignore_changes or other lifecycle.
  assert {
    condition     = output.blocks["resource aws_secretsmanager_secret_version db"] == "for_each = local.logins secret_id = aws_secretsmanager_secret.db[each.key].id secret_string_wo = jsonencode({ username = \"elastic_trainer_$${var.environment}_$${each.key}\" password = ephemeral.aws_secretsmanager_random_password.db[each.key].random_password }) secret_string_wo_version = local.password_versions[each.key]"
    error_message = "A secret version is not write-only, or its username or version number changed."
  }

  assert {
    condition = alltrue([for n in ["owner", "app"] : output.blocks["variable ${n}_password_version"] ==
    "type = number default = 1 validation { condition = var.${n}_password_version >= 1 && floor(var.${n}_password_version) == var.${n}_password_version error_message = \"${n}_password_version must be a whole number, 1 or more.\" }"])
    error_message = "A version variable's default or validation changed."
  }

  assert {
    condition     = output.blocks["variable environment"] == "type = string validation { condition = contains([\"dev\", \"prod\"], var.environment) error_message = \"environment must be dev or prod.\" }"
    error_message = "The environment variable changed."
  }

  # Names only: no ARN and no value leaves the module.
  assert {
    condition = (
      output.blocks["output owner_secret_name"] == "value = one([for k, s in aws_secretsmanager_secret.db : s.name if k == \"owner\"])" &&
      output.blocks["output app_secret_name"] == "value = one([for k, s in aws_secretsmanager_secret.db : s.name if k == \"app\"])"
    )
    error_message = "An output is not a secret name."
  }
}

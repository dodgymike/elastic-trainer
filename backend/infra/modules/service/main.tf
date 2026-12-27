data "aws_caller_identity" "current" {}

data "aws_region" "current" {}

locals {
  project = "elastic-trainer"
  prefix  = "${local.project}-${var.environment}-"

  # One URL is both issuer and audience, so an environment cannot accept another's tokens.
  token_url = {
    dev  = "https://api.trainer-dev.elasticninja.com"
    prod = "https://api.trainer.elasticninja.com"
  }[var.environment]

  # active_table_name is set only after a restore; otherwise the managed table is in use.
  active_table_name = coalesce(var.active_table_name, aws_dynamodb_table.main.name)
  active_table_arn  = var.active_table_name == null ? aws_dynamodb_table.main.arn : "arn:aws:dynamodb:${local.region}:${local.account_id}:table/${var.active_table_name}"

  tags = {
    project     = local.project
    environment = var.environment
  }

  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.region
}

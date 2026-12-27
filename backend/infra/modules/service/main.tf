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

  tags = {
    project     = local.project
    environment = var.environment
  }

  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.region
}

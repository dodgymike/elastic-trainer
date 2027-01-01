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

  # Nothing at all while off, so that turning CloudFront on doesn't touch the function.
  # The number of secrets is not a secret, and hiding it would hide every other setting in a plan.
  origin_lock_environment = var.origin_lock_mode == "off" ? {} : merge(
    { ORIGIN_LOCK_MODE = var.origin_lock_mode, ORIGIN_SECRET = var.origin_secrets[0] },
    nonsensitive(length(var.origin_secrets)) > 1 ? { ORIGIN_SECRET_ALSO_ACCEPTED = var.origin_secrets[1] } : {},
  )

  # As above: nothing at all while off.
  web_environment = var.web_origin == "" ? {} : { WEB_ORIGIN = var.web_origin }

  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.region
}

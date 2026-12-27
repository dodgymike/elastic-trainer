provider "aws" {
  region              = "eu-west-1"
  allowed_account_ids = [var.aws_account_id]
}

# The token comes only from CLOUDFLARE_API_TOKEN.
provider "cloudflare" {}

module "service" {
  source = "../../modules/service"

  environment = "dev"

  api_zip_path                 = var.api_zip_path
  sweep_zip_path               = var.sweep_zip_path
  google_client_id             = var.google_client_id
  alarm_email                  = var.alarm_email
  access_logs_enabled          = var.access_logs_enabled
  api_reserved_concurrency     = var.api_reserved_concurrency
  sweep_reserved_concurrency   = var.sweep_reserved_concurrency
  disable_execute_api_endpoint = var.disable_execute_api_endpoint
  db_cluster_arn               = var.db_cluster_arn
  db_name                      = var.db_name
}

module "domain" {
  source = "../../modules/domain"

  project               = "elastic-trainer"
  environment           = "dev"
  hostname              = "api.trainer-dev.elasticninja.com"
  zone_name             = "elasticninja.com"
  api_id                = module.service.api_id
  stage_name            = module.service.stage_id
  alarm_topic_arn       = module.service.alarm_topic_arn
  custom_domain_enabled = var.custom_domain_enabled
}

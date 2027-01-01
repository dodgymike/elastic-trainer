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
  web_origin                   = var.web_origin
  origin_lock_mode             = var.origin_lock_mode
  origin_secrets               = var.edge_enabled ? module.edge[0].origin_secrets : []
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

  # Never module.edge[*]: that waits for all of the edge module, which itself waits for this one.
  edge_dns_enabled       = var.edge_api_dns_enabled
  edge_target            = var.edge_enabled ? module.edge[0].distribution_domain_name : null
  edge_validation_option = var.edge_enabled ? module.edge[0].api_validation_option : null
}

module "edge" {
  source = "../../modules/edge"
  count  = var.edge_enabled ? 1 : 0

  project             = "elastic-trainer"
  environment         = "dev"
  zone_name           = "elasticninja.com"
  zone_id             = module.domain.zone_id
  api_hostname        = "api.trainer-dev.elasticninja.com"
  site_hostname       = "trainer.elasticninja.com"
  api_endpoint        = module.service.api_endpoint
  api_validation_fqdn = module.domain.validation_fqdn

  request_limit               = var.edge_request_limit
  origin_secret_version       = var.origin_secret_version
  origin_secret_also_accepted = var.origin_secret_also_accepted
}

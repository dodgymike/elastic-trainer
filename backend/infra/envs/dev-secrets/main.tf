provider "aws" {
  region              = "eu-west-1"
  allowed_account_ids = [var.aws_account_id]
}

module "db_secrets" {
  source = "../../modules/db_secrets"

  environment = "dev"

  owner_password_version = var.owner_password_version
  app_password_version   = var.app_password_version
}

terraform {
  required_version = "~> 1.15"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
  }

  # bucket and region come from dev.tfbackend.
  backend "s3" {
    key          = "elastic-trainer/dev-secrets/terraform.tfstate"
    encrypt      = true
    use_lockfile = true
  }
}

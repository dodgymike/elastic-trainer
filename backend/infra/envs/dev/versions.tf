terraform {
  required_version = "~> 1.15"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
    cloudflare = {
      source  = "cloudflare/cloudflare"
      version = "~> 4.52"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.9"
    }
  }

  # bucket and region come from dev.tfbackend.
  backend "s3" {
    key          = "elastic-trainer/dev/terraform.tfstate"
    encrypt      = true
    use_lockfile = true
  }
}

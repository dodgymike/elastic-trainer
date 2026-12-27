# Mocks cannot plan the ephemeral password, so these runs compare the source, block by block.
mock_provider "aws" {}

run "source" {
  command = plan

  module {
    source = "../../modules/db_secrets/tests/source"
  }

  variables {
    dir = "."
  }

  assert {
    condition     = output.rest == "" && output.json_files == 0
    error_message = "There is Terraform outside the checked blocks."
  }

  # One provider, one module, no resource or data source.
  assert {
    condition = jsonencode(sort(keys(output.blocks))) == jsonencode(sort([
      "terraform", "provider aws", "module db_secrets",
      "variable aws_account_id", "variable owner_password_version", "variable app_password_version",
      "output owner_secret_name", "output app_secret_name",
    ]))
    error_message = "A block was added or removed."
  }

  # Its own state key, encrypted and locked.
  assert {
    condition     = output.blocks["terraform"] == "required_version = \"~> 1.15\" required_providers { aws = { source = \"hashicorp/aws\" version = \"~> 6.75\" } } backend \"s3\" { key = \"elastic-trainer/dev-secrets/terraform.tfstate\" encrypt = true use_lockfile = true }"
    error_message = "The backend or the required versions changed."
  }

  assert {
    condition     = output.blocks["provider aws"] == "region = \"eu-west-1\" allowed_account_ids = [var.aws_account_id]"
    error_message = "The account guard or the region changed."
  }

  assert {
    condition     = output.blocks["variable aws_account_id"] == "type = string description = \"The only account a plan may run against.\" validation { condition = can(regex(\"^[0-9]{12}$\", var.aws_account_id)) error_message = \"aws_account_id must be 12 digits.\" }"
    error_message = "The account id variable changed."
  }

  assert {
    condition     = output.blocks["module db_secrets"] == "source = \"../../modules/db_secrets\" environment = \"dev\" owner_password_version = var.owner_password_version app_password_version = var.app_password_version"
    error_message = "The module call changed."
  }

  # The validation is in the module.
  assert {
    condition = alltrue([for n in ["owner", "app"] :
    output.blocks["variable ${n}_password_version"] == "type = number"])
    error_message = "A version variable changed: it must have no default."
  }

  assert {
    condition     = length(regexall("(?m)^allowed_account_ids = \\[\"REPLACE_WITH_ACCOUNT_ID\"\\]$", file("${var.dir}/dev.tfbackend.example"))) == 1
    error_message = "The backend example lost its account guard."
  }

  assert {
    condition     = length(regexall("(?m)^(owner|app)_password_version *= 1$", file("${var.dir}/dev.tfvars.example"))) == 2
    error_message = "The tfvars example must set both version numbers to 1."
  }

  assert {
    condition = (
      output.blocks["output owner_secret_name"] == "value = module.db_secrets.owner_secret_name" &&
      output.blocks["output app_secret_name"] == "value = module.db_secrets.app_secret_name"
    )
    error_message = "An output is not a secret name."
  }
}

# The keys must differ, or one apply would replace the other's state.
run "service_state_key" {
  command = plan

  module {
    source = "../../modules/db_secrets/tests/source"
  }

  variables {
    dir = "../dev"
  }

  assert {
    condition     = jsonencode(regexall("(?m)\\bkey = \"([^\"]+)\"", output.blocks["terraform"])) == jsonencode([["elastic-trainer/dev/terraform.tfstate"]])
    error_message = "The service's state key changed."
  }
}

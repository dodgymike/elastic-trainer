variable "project" {
  type     = string
  nullable = false

  validation {
    condition     = var.project == "elastic-trainer"
    error_message = "project must be elastic-trainer."
  }
}

variable "environment" {
  type     = string
  nullable = false

  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
  }
}

variable "hostname" {
  type     = string
  nullable = false

  # A bad environment or zone_name is left to its own validation.
  validation {
    condition = (
      !contains(["dev", "prod"], var.environment) ||
      !can(regex("^([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]([a-z0-9-]*[a-z0-9])?$", var.zone_name)) ||
      var.hostname == "api.${var.environment == "prod" ? "trainer" : "trainer-dev"}.${var.zone_name}"
    )
    error_message = "hostname must be api.trainer-dev.<zone_name> for dev, or api.trainer.<zone_name> for prod."
  }
}

variable "zone_name" {
  type     = string
  nullable = false

  validation {
    condition     = can(regex("^([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]([a-z0-9-]*[a-z0-9])?$", var.zone_name))
    error_message = "zone_name must be a lower-case DNS domain with no trailing dot."
  }
}

variable "api_id" {
  type     = string
  nullable = false

  validation {
    condition     = trimspace(var.api_id) != ""
    error_message = "api_id must not be empty."
  }
}

variable "stage_name" {
  type     = string
  nullable = false

  validation {
    condition     = var.stage_name == "$default"
    error_message = "stage_name must be $default, the only stage the service has."
  }
}

variable "alarm_topic_arn" {
  type     = string
  nullable = false

  # The account part may be empty, so that tests need no account id.
  validation {
    condition     = can(regex("^arn:aws:sns:eu-west-1:[0-9]*:[A-Za-z0-9_-]+$", var.alarm_topic_arn))
    error_message = "alarm_topic_arn must be an SNS topic ARN in eu-west-1."
  }
}

# Off first, so the certificate can be applied before the domain without -target.
variable "custom_domain_enabled" {
  type     = bool
  default  = false
  nullable = false
}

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

variable "zone_name" {
  type     = string
  nullable = false
}

variable "zone_id" {
  type     = string
  nullable = false
}

variable "api_hostname" {
  type     = string
  nullable = false

  validation {
    condition     = can(regex("^[a-z0-9.-]+$", var.api_hostname)) && endswith(var.api_hostname, ".${var.zone_name}")
    error_message = "api_hostname must be a lower-case name inside zone_name."
  }
}

variable "site_hostname" {
  type     = string
  nullable = false

  validation {
    condition = (
      can(regex("^[a-z0-9.-]+$", var.site_hostname)) && endswith(var.site_hostname, ".${var.zone_name}") &&
      var.site_hostname != var.api_hostname
    )
    error_message = "site_hostname must be a lower-case name inside zone_name, and not api_hostname."
  }
}

# The API's default execute-api address, with https://.
variable "api_endpoint" {
  type     = string
  nullable = false

  validation {
    condition     = can(regex("^https://[a-z0-9]+\\.execute-api\\.eu-west-1\\.amazonaws\\.com$", var.api_endpoint))
    error_message = "api_endpoint must be the API's default https address in eu-west-1."
  }
}

# The API hostname's validation record belongs to modules/domain: ACM gives a hostname one record per account.
variable "api_validation_fqdn" {
  type     = string
  nullable = false
}

# The app stops uploading for an hour after a 403 that it doesn't know. The minimum is what the API allows one account,
# 60 a minute, and leaves no room for anything else.
variable "request_limit" {
  type        = number
  default     = 600
  nullable    = false
  description = "Requests allowed per address in 5 minutes, for the API and the website together."

  validation {
    condition     = var.request_limit >= 300 && var.request_limit <= 10000 && floor(var.request_limit) == var.request_limit
    error_message = "request_limit must be a whole number from 300 to 10000."
  }
}

variable "origin_secret_version" {
  type        = number
  default     = 1
  nullable    = false
  description = "The version of the origin secret that CloudFront sends."

  validation {
    condition     = var.origin_secret_version >= 1 && floor(var.origin_secret_version) == var.origin_secret_version
    error_message = "origin_secret_version must be a whole number from 1."
  }
}

variable "origin_secret_also_accepted" {
  type        = number
  default     = null
  description = "During a rotation only: another version that the API accepts."

  validation {
    condition = var.origin_secret_also_accepted == null ? true : (
      var.origin_secret_also_accepted >= 1 && var.origin_secret_also_accepted != var.origin_secret_version &&
      floor(var.origin_secret_also_accepted) == var.origin_secret_also_accepted
    )
    error_message = "origin_secret_also_accepted must be a whole number from 1 other than origin_secret_version."
  }
}

variable "aws_account_id" {
  type        = string
  description = "The only account a plan may run against."

  validation {
    condition     = can(regex("^[0-9]{12}$", var.aws_account_id))
    error_message = "aws_account_id must be 12 digits."
  }
}

variable "api_zip_path" {
  type = string
}

variable "sweep_zip_path" {
  type = string
}

variable "google_client_id" {
  type = string

  validation {
    condition     = can(regex("^[A-Za-z0-9-]+\\.apps\\.googleusercontent\\.com$", var.google_client_id))
    error_message = "google_client_id must be an OAuth client id ending in .apps.googleusercontent.com."
  }
}

variable "alarm_email" {
  type      = string
  sensitive = true
}

variable "access_logs_enabled" {
  type    = bool
  default = false
}

# At most this many requests run at once, which bounds cost and database load. 0 stops the function
# (see ../../README.md).
variable "api_reserved_concurrency" {
  type     = number
  default  = 10
  nullable = false

  validation {
    condition     = var.api_reserved_concurrency >= 0 && var.api_reserved_concurrency <= 100 && floor(var.api_reserved_concurrency) == var.api_reserved_concurrency
    error_message = "api_reserved_concurrency must be a whole number from 0 to 100."
  }
}

variable "sweep_reserved_concurrency" {
  type     = number
  default  = 1
  nullable = false

  validation {
    condition     = var.sweep_reserved_concurrency >= 0 && var.sweep_reserved_concurrency <= 5 && floor(var.sweep_reserved_concurrency) == var.sweep_reserved_concurrency
    error_message = "sweep_reserved_concurrency must be a whole number from 0 to 5."
  }
}

variable "disable_execute_api_endpoint" {
  type    = bool
  default = false
}

# Off until the certificate is issued (see ../../modules/domain/README.md).
variable "custom_domain_enabled" {
  type    = bool
  default = false
}

variable "db_cluster_arn" {
  type = string

  validation {
    condition     = try(split(":", var.db_cluster_arn)[4], "") == var.aws_account_id
    error_message = "db_cluster_arn must be a cluster ARN in the account aws_account_id."
  }
}

# Set only after a restore (see ../../README.md).
variable "db_name" {
  type    = string
  default = null
}

# The website's origin. Empty turns the website's routes off.
variable "web_origin" {
  type     = string
  default  = ""
  nullable = false
}

# CloudFront and AWS WAF in front of the API. The four steps are in ../../README.md, "Putting CloudFront in front".
variable "edge_enabled" {
  type     = bool
  default  = false
  nullable = false

  validation {
    condition     = !(var.edge_enabled && var.disable_execute_api_endpoint)
    error_message = "CloudFront reaches the API at its default address, so disable_execute_api_endpoint must be false."
  }
}

variable "edge_request_limit" {
  type     = number
  default  = 600
  nullable = false
}

variable "edge_api_dns_enabled" {
  type     = bool
  default  = false
  nullable = false

  validation {
    condition     = !var.edge_api_dns_enabled || var.edge_enabled
    error_message = "edge_api_dns_enabled needs edge_enabled."
  }
}

variable "origin_lock_mode" {
  type     = string
  default  = "off"
  nullable = false

  validation {
    condition     = var.origin_lock_mode == "off" || var.edge_enabled
    error_message = "origin_lock_mode needs edge_enabled."
  }

  # Otherwise the API would refuse every request to its own hostname.
  validation {
    condition     = var.origin_lock_mode != "enforce" || var.edge_api_dns_enabled
    error_message = "origin_lock_mode can be enforce only with edge_api_dns_enabled."
  }
}

# Both change only in a rotation (see ../../README.md).
variable "origin_secret_version" {
  type     = number
  default  = 1
  nullable = false
}

variable "origin_secret_also_accepted" {
  type    = number
  default = null
}

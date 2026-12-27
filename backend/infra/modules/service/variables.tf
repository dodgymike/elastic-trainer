variable "environment" {
  type = string

  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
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
}

variable "alarm_email" {
  type      = string
  sensitive = true
}

# Off by default: starting log delivery may change a CloudWatch Logs resource policy (owner's decision).
variable "access_logs_enabled" {
  type    = bool
  default = false
}

variable "disable_execute_api_endpoint" {
  type    = bool
  default = false
}

variable "default_rate_limit" {
  type    = number
  default = 50

  validation {
    condition     = var.default_rate_limit > 0 && var.default_rate_limit <= 100
    error_message = "default_rate_limit must be greater than 0 and at most 100."
  }
}

variable "default_burst_limit" {
  type    = number
  default = 100

  validation {
    condition     = var.default_burst_limit > 0 && var.default_burst_limit <= 200
    error_message = "default_burst_limit must be greater than 0 and at most 200."
  }
}

variable "auth_rate_limit" {
  type    = number
  default = 5

  validation {
    condition     = var.auth_rate_limit > 0 && var.auth_rate_limit <= 100
    error_message = "auth_rate_limit must be greater than 0 and at most 100."
  }
}

variable "auth_burst_limit" {
  type    = number
  default = 10

  validation {
    condition     = var.auth_burst_limit > 0 && var.auth_burst_limit <= 200
    error_message = "auth_burst_limit must be greater than 0 and at most 200."
  }
}

variable "api_timeout" {
  type    = number
  default = 10
}

variable "sweep_timeout" {
  type    = number
  default = 300
}

# A 256 KB request of tiny objects allocated about 53 MB in a test, so 256 MB leaves room for Go's garbage collector.
variable "api_memory_size" {
  type    = number
  default = 256

  validation {
    condition     = var.api_memory_size >= 256
    error_message = "api_memory_size must be at least 256."
  }
}

variable "sweep_memory_size" {
  type    = number
  default = 256
}

variable "api_reserved_concurrency" {
  type    = number
  default = null
}

variable "sweep_reserved_concurrency" {
  type    = number
  default = null
}

variable "sweep_schedule" {
  type    = string
  default = "rate(1 day)"
}

variable "budget_limit_usd" {
  type    = number
  default = 10
}

# Name of the table Terraform manages; null means <prefix>data. Change it only as infra/README.md describes.
variable "managed_table_name" {
  type    = string
  default = null

  validation {
    condition     = var.managed_table_name == null ? true : can(regex("^elastic-trainer-${var.environment}-[A-Za-z0-9_.-]+$", var.managed_table_name))
    error_message = "managed_table_name must be a table name starting with elastic-trainer-<env>-."
  }
}

# A restored copy of the table (see infra/README.md). Null means the table Terraform manages.
variable "active_table_name" {
  type    = string
  default = null

  validation {
    condition     = var.active_table_name == null ? true : can(regex("^elastic-trainer-${var.environment}-[A-Za-z0-9_.-]+$", var.active_table_name))
    error_message = "active_table_name must be a table name starting with elastic-trainer-<env>-."
  }
}

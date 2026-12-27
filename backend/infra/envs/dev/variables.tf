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
}

variable "alarm_email" {
  type      = string
  sensitive = true
}

variable "access_logs_enabled" {
  type    = bool
  default = false
}

variable "api_reserved_concurrency" {
  type    = number
  default = null
}

variable "sweep_reserved_concurrency" {
  type    = number
  default = null
}

variable "disable_execute_api_endpoint" {
  type    = bool
  default = false
}

# Set only when retiring a table after a restore (see ../../README.md).
variable "managed_table_name" {
  type    = string
  default = null
}

# Set only after a restore (see ../../README.md).
variable "active_table_name" {
  type    = string
  default = null
}

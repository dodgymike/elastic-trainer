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

# Checked here, not in envs/dev: a failed root validation prints the tfvars line, address and all.
variable "alarm_email" {
  type      = string
  sensitive = true

  validation {
    condition = (
      can(regex("^[^@\\s,;<>]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$", var.alarm_email)) &&
      !can(regex("(?i)[@.]example\\.com$", var.alarm_email))
    )
    error_message = "alarm_email must be one email address, and not a placeholder at example.com."
  }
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

# For each of the sign-in routes on its own.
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
  default = 20

  validation {
    condition     = var.api_timeout >= 1 && var.api_timeout <= 29
    error_message = "api_timeout must be between 1 and 29 seconds."
  }
}

# The stop procedure waits 5 minutes for running invocations.
variable "sweep_timeout" {
  type    = number
  default = 300

  validation {
    condition     = var.sweep_timeout >= 1 && var.sweep_timeout <= 300
    error_message = "sweep_timeout must be between 1 and 300 seconds."
  }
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

variable "sweep_schedule" {
  type    = string
  default = "rate(1 day)"
}

variable "budget_limit_usd" {
  type    = number
  default = 10
}

variable "db_cluster_arn" {
  type        = string
  description = "The Aurora cluster the functions reach through the RDS Data API."

  # No wildcard can match, because the ARN is used as an IAM resource.
  validation {
    condition     = can(regex("^arn:aws:rds:eu-west-1:[0-9]{12}:cluster:[A-Za-z][A-Za-z0-9-]*$", var.db_cluster_arn))
    error_message = "db_cluster_arn must be the ARN of one RDS cluster in eu-west-1."
  }
}

# Set only after a restore (see ../../README.md). Null means elastic_trainer_<env>.
variable "db_name" {
  type    = string
  default = null

  validation {
    condition     = var.db_name == null ? true : can(regex("^elastic_trainer_${var.environment}(_[a-z0-9_]+)?$", var.db_name))
    error_message = "db_name must be elastic_trainer_<env>, optionally followed by _ and lower-case letters, digits or _."
  }
}

# The website's origin, as browsers send it. Empty turns the website's routes off: they answer 404.
variable "web_origin" {
  type     = string
  default  = ""
  nullable = false

  validation {
    condition     = var.web_origin == "" || can(regex("^https://[a-z0-9-]+(\\.[a-z0-9-]+)+$", var.web_origin))
    error_message = "web_origin must be empty or an https origin: lower case, with no port, path or final slash."
  }
}

# Whether the API requires the secret header that CloudFront adds: "log" only reports requests without it.
variable "origin_lock_mode" {
  type     = string
  default  = "off"
  nullable = false

  validation {
    condition     = contains(["off", "log", "enforce"], var.origin_lock_mode)
    error_message = "origin_lock_mode must be off, log or enforce."
  }
}

# The secret that CloudFront sends, then during a rotation the other one to accept.
variable "origin_secrets" {
  type      = list(string)
  default   = []
  nullable  = false
  sensitive = true

  validation {
    condition     = length(var.origin_secrets) <= 2 && (var.origin_lock_mode == "off" || length(var.origin_secrets) > 0)
    error_message = "origin_secrets must hold 1 or 2 secrets unless origin_lock_mode is off."
  }
}

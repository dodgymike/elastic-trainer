variable "environment" {
  type = string

  validation {
    condition     = contains(["dev", "prod"], var.environment)
    error_message = "environment must be dev or prod."
  }
}

# Raise one to rotate that password (see ../../README.md).
variable "owner_password_version" {
  type    = number
  default = 1

  validation {
    condition     = var.owner_password_version >= 1 && floor(var.owner_password_version) == var.owner_password_version
    error_message = "owner_password_version must be a whole number, 1 or more."
  }
}

variable "app_password_version" {
  type    = number
  default = 1

  validation {
    condition     = var.app_password_version >= 1 && floor(var.app_password_version) == var.app_password_version
    error_message = "app_password_version must be a whole number, 1 or more."
  }
}

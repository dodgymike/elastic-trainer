variable "aws_account_id" {
  type        = string
  description = "The only account a plan may run against."

  validation {
    condition     = can(regex("^[0-9]{12}$", var.aws_account_id))
    error_message = "aws_account_id must be 12 digits."
  }
}

# No default: a missing number must be an error, not a rotation. Going back replaces the password again.
variable "owner_password_version" {
  type = number
}

variable "app_password_version" {
  type = number
}

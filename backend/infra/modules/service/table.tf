# Always encrypted; a server_side_encryption block would switch to a shared account key.
resource "aws_dynamodb_table" "main" {
  name         = coalesce(var.managed_table_name, "${local.prefix}data")
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "pk"
  range_key    = "sk"

  deletion_protection_enabled = true

  attribute {
    name = "pk"
    type = "S"
  }

  attribute {
    name = "sk"
    type = "S"
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }

  point_in_time_recovery {
    enabled                 = true
    recovery_period_in_days = 7
  }

  tags = local.tags

  lifecycle {
    prevent_destroy = true

    postcondition {
      condition     = self.point_in_time_recovery[0].recovery_period_in_days == 7
      error_message = "Point-in-time recovery must be 7 days."
    }
  }
}

# A restored copy must carry the managed table's settings before the functions may use it.
data "aws_dynamodb_table" "active" {
  count = var.active_table_name == null ? 0 : 1
  name  = var.active_table_name

  lifecycle {
    postcondition {
      condition     = self.hash_key == "pk" && self.range_key == "sk"
      error_message = "The restored table must have the keys pk and sk."
    }
    postcondition {
      condition     = anytrue([for t in self.ttl : t.enabled && t.attribute_name == "expiresAt"])
      error_message = "The restored table must have TTL enabled on expiresAt."
    }
    postcondition {
      condition     = self.deletion_protection_enabled
      error_message = "The restored table must have deletion protection on."
    }
    postcondition {
      condition     = anytrue([for p in self.point_in_time_recovery : p.enabled && p.recovery_period_in_days == 7])
      error_message = "The restored table must have 7-day point-in-time recovery."
    }
  }
}

locals {
  project = "elastic-trainer"
  logins  = toset(["owner", "app"])

  password_versions = {
    owner = var.owner_password_version
    app   = var.app_password_version
  }
}

resource "aws_secretsmanager_secret" "db" {
  for_each = local.logins

  name                    = "${local.project}-${var.environment}-db-${each.key}"
  recovery_window_in_days = 30

  tags = {
    project     = local.project
    environment = var.environment
  }

  lifecycle {
    prevent_destroy = true
  }
}

# Ephemeral and write-only, so in normal use a password never reaches the state or a plan. After a failed apply that
# may not hold: see ../../README.md.
ephemeral "aws_secretsmanager_random_password" "db" {
  for_each = local.logins

  # This length and character set also keep it masked in provider debug logs.
  password_length     = 40
  exclude_punctuation = true
}

# A new version number replaces this resource; its delete leaves AWSCURRENT alone, so keep the default order.
resource "aws_secretsmanager_secret_version" "db" {
  for_each = local.logins

  secret_id = aws_secretsmanager_secret.db[each.key].id
  secret_string_wo = jsonencode({
    username = "elastic_trainer_${var.environment}_${each.key}"
    password = ephemeral.aws_secretsmanager_random_password.db[each.key].random_password
  })
  secret_string_wo_version = local.password_versions[each.key]
}

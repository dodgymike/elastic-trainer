# Metadata only. A secret version data source would put the password in the state.
data "aws_secretsmanager_secret" "db_app" {
  name = "${local.prefix}db-app"
}

locals {
  db_name = coalesce(var.db_name, "elastic_trainer_${var.environment}")

  # No transaction actions: only the schema tool, run by a person, uses transactions.
  database_statements = [
    {
      Sid      = "Database"
      Effect   = "Allow"
      Action   = ["rds-data:ExecuteStatement"]
      Resource = var.db_cluster_arn
    },
    {
      Sid      = "DatabaseSecret"
      Effect   = "Allow"
      Action   = ["secretsmanager:GetSecretValue"]
      Resource = data.aws_secretsmanager_secret.db_app.arn
    },
  ]

  database_environment = {
    DB_CLUSTER_ARN = var.db_cluster_arn
    DB_SECRET_ARN  = data.aws_secretsmanager_secret.db_app.arn
    DB_NAME        = local.db_name
  }
}

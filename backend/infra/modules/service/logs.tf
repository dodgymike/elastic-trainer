resource "aws_cloudwatch_log_group" "api" {
  name              = "${local.prefix}api"
  retention_in_days = 14
  tags              = local.tags
}

resource "aws_cloudwatch_log_group" "sweep" {
  name              = "${local.prefix}sweep"
  retention_in_days = 14
  tags              = local.tags
}

resource "aws_cloudwatch_log_group" "access" {
  name              = "${local.prefix}access"
  retention_in_days = 14
  tags              = local.tags
}

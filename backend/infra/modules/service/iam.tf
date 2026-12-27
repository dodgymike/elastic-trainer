locals {
  lambda_assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "lambda.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role" "api" {
  name               = "${local.prefix}api"
  assume_role_policy = local.lambda_assume_role_policy
  tags               = local.tags
}

resource "aws_iam_role_policy" "api" {
  name = "${local.prefix}api"
  role = aws_iam_role.api.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [
        {
          Sid    = "Table"
          Effect = "Allow"
          Action = [
            "dynamodb:ConditionCheckItem",
            "dynamodb:DeleteItem",
            "dynamodb:GetItem",
            "dynamodb:PutItem",
            "dynamodb:UpdateItem",
          ]
          Resource = local.active_table_arn
        },
        {
          Sid      = "Logs"
          Effect   = "Allow"
          Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
          Resource = "${aws_cloudwatch_log_group.api.arn}:*"
        },
      ],
      [for s in local.signing_use : merge(s, { Resource = aws_kms_key.signing.arn })],
      [for s in local.mac_use : merge(s, { Resource = aws_kms_key.mac.arn })],
    )
  })
}

resource "aws_iam_role" "sweep" {
  name               = "${local.prefix}sweep"
  assume_role_policy = local.lambda_assume_role_policy
  tags               = local.tags
}

resource "aws_iam_role_policy" "sweep" {
  name = "${local.prefix}sweep"
  role = aws_iam_role.sweep.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "Table"
        Effect = "Allow"
        Action = [
          "dynamodb:DeleteItem",
          "dynamodb:GetItem",
          "dynamodb:PutItem",
          "dynamodb:Query",
          "dynamodb:Scan",
          "dynamodb:UpdateItem",
        ]
        Resource = local.active_table_arn
      },
      {
        Sid      = "Logs"
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.sweep.arn}:*"
      },
    ]
  })
}

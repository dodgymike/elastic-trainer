locals {
  # Administration only, no use of the keys. PutKeyPolicy stays so the policy can always be changed.
  kms_admin_statement = {
    Sid       = "Administration"
    Effect    = "Allow"
    Principal = { AWS = "arn:aws:iam::${local.account_id}:root" }
    Action = [
      "kms:CancelKeyDeletion",
      "kms:CreateAlias",
      "kms:DeleteAlias",
      "kms:DescribeKey",
      "kms:DisableKey",
      "kms:EnableKey",
      "kms:GetKeyPolicy",
      "kms:GetKeyRotationStatus",
      "kms:ListGrants",
      "kms:ListKeyPolicies",
      "kms:ListResourceTags",
      "kms:PutKeyPolicy",
      "kms:ScheduleKeyDeletion",
      "kms:TagResource",
      "kms:UntagResource",
      "kms:UpdateAlias",
      "kms:UpdateKeyDescription",
    ]
    Resource = "*"
  }

  # Stored account hashes depend on the HMAC key, so its policy grants no way to delete or disable it.
  mac_admin_statement = merge(local.kms_admin_statement, {
    Action = [
      "kms:CancelKeyDeletion",
      "kms:CreateAlias",
      "kms:DeleteAlias",
      "kms:DescribeKey",
      "kms:EnableKey",
      "kms:GetKeyPolicy",
      "kms:GetKeyRotationStatus",
      "kms:ListGrants",
      "kms:ListKeyPolicies",
      "kms:ListResourceTags",
      "kms:PutKeyPolicy",
      "kms:TagResource",
      "kms:UntagResource",
      "kms:UpdateAlias",
      "kms:UpdateKeyDescription",
    ]
  })

  # Shared by the key policies and the api role policy, so the two grants cannot differ.
  signing_use = [
    {
      Sid       = "Sign"
      Effect    = "Allow"
      Action    = ["kms:Sign"]
      Condition = { StringEquals = { "kms:SigningAlgorithm" = "ECDSA_SHA_256" } }
    },
    {
      Sid    = "PublicKey"
      Effect = "Allow"
      Action = ["kms:GetPublicKey"]
    },
  ]

  # No VerifyMac: the code checks a MAC by computing it again.
  mac_use = [
    {
      Sid       = "Mac"
      Effect    = "Allow"
      Action    = ["kms:GenerateMac"]
      Condition = { StringEquals = { "kms:MacAlgorithm" = "HMAC_SHA_256" } }
    },
  ]
}

resource "aws_kms_key" "signing" {
  description              = "${local.prefix}signing"
  customer_master_key_spec = "ECC_NIST_P256"
  key_usage                = "SIGN_VERIFY"
  deletion_window_in_days  = 30

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([local.kms_admin_statement], [
      for s in local.signing_use : merge(s, { Principal = { AWS = aws_iam_role.api.arn }, Resource = "*" })
    ])
  })

  tags = local.tags

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_kms_alias" "signing" {
  name          = "alias/${local.prefix}signing"
  target_key_id = aws_kms_key.signing.key_id
}

# Stored hashes of Google account ids use this key: losing it cuts every user off from their account.
resource "aws_kms_key" "mac" {
  description              = "${local.prefix}mac: do not delete, every user's account lookup depends on this key"
  customer_master_key_spec = "HMAC_256"
  key_usage                = "GENERATE_VERIFY_MAC"
  deletion_window_in_days  = 30

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([local.mac_admin_statement], [
      for s in local.mac_use : merge(s, { Principal = { AWS = aws_iam_role.api.arn }, Resource = "*" })
    ])
  })

  tags = local.tags

  lifecycle {
    prevent_destroy = true

    # On this key because its loss could not be made good, and a key cannot be moved to another region.
    precondition {
      condition     = local.region == "eu-west-1"
      error_message = "The AWS provider must use eu-west-1."
    }
  }
}

resource "aws_kms_alias" "mac" {
  name          = "alias/${local.prefix}mac"
  target_key_id = aws_kms_key.mac.key_id
}

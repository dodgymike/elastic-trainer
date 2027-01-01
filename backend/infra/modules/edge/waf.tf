# Sign-in calls only.
locals {
  sign_in_paths = ["/v1/auth/google", "/v1/auth/nonce", "/v1/web/session"]
}

# No aws_wafv2_web_acl_logging_configuration and no samples: both would store IP addresses.
resource "aws_wafv2_web_acl" "edge" {
  region = local.edge_region
  name   = "${local.prefix}edge"
  scope  = "CLOUDFRONT"
  tags   = local.tags

  default_action {
    allow {}
  }

  rule {
    name     = "sign-in-rate"
    priority = 1

    action {
      block {}
    }

    statement {
      rate_based_statement {
        aggregate_key_type    = "IP"
        evaluation_window_sec = 300
        limit                 = var.sign_in_limit

        scope_down_statement {
          and_statement {
            statement {
              byte_match_statement {
                positional_constraint = "EXACTLY"
                search_string         = "POST"

                field_to_match {
                  method {}
                }

                text_transformation {
                  priority = 0
                  type     = "NONE"
                }
              }
            }

            statement {
              or_statement {
                dynamic "statement" {
                  for_each = local.sign_in_paths

                  content {
                    byte_match_statement {
                      positional_constraint = "EXACTLY"
                      search_string         = statement.value

                      field_to_match {
                        uri_path {}
                      }

                      # Other spellings of a path count as the path itself.
                      text_transformation {
                        priority = 0
                        type     = "URL_DECODE"
                      }

                      text_transformation {
                        priority = 1
                        type     = "NORMALIZE_PATH"
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "${local.prefix}sign-in-rate"
      sampled_requests_enabled   = false
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "${local.prefix}edge"
    sampled_requests_enabled   = false
  }
}

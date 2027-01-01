# One limit for all requests of an address. AWS refused a web ACL that counted only the sign-in calls for the free plan.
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
    name     = "request-rate"
    priority = 1

    action {
      block {}
    }

    statement {
      rate_based_statement {
        aggregate_key_type    = "IP"
        evaluation_window_sec = 300
        limit                 = var.request_limit
      }
    }

    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "${local.prefix}request-rate"
      sampled_requests_enabled   = false
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "${local.prefix}edge"
    sampled_requests_enabled   = false
  }
}

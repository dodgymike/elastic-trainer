data "aws_region" "current" {}

data "cloudflare_zone" "main" {
  name = var.zone_name
}

locals {
  tags = {
    project     = var.project
    environment = var.environment
  }

  # The regional certificate goes once the hostname points at CloudFront and the custom domain is off.
  regional = var.custom_domain_enabled || !var.edge_dns_enabled

  # ACM gives a hostname the same record in every region, so taking it from the edge certificate changes nothing.
  # Only from edge_dns_enabled on, because that certificate must exist by then: an unknown value would replace the record.
  validation_option = (
    var.edge_dns_enabled ? var.edge_validation_option : one(aws_acm_certificate.api[0].domain_validation_options)
  )
}

resource "aws_acm_certificate" "api" {
  count = local.regional ? 1 : 0

  domain_name       = var.hostname
  validation_method = "DNS"
  tags              = local.tags

  lifecycle {
    create_before_destroy = true

    precondition {
      condition     = data.aws_region.current.region == "eu-west-1"
      error_message = "The AWS provider must use eu-west-1."
    }
  }
}

# Relative to the zone, as an import would store it.
resource "cloudflare_record" "validation" {
  zone_id = data.cloudflare_zone.main.id
  name    = trimsuffix(trimsuffix(local.validation_option.resource_record_name, "."), ".${var.zone_name}")
  type    = local.validation_option.resource_record_type
  content = trimsuffix(local.validation_option.resource_record_value, ".")
  ttl     = 300
  proxied = false

  # ACM renews the certificates here and in modules/edge through this record; without it renewal fails.
  lifecycle {
    prevent_destroy = true

    # ACM's values are unknown in the first plan, so these are checked at apply, before the write.
    precondition {
      condition     = local.validation_option.resource_record_type == "CNAME"
      error_message = "The ACM validation record must be a CNAME."
    }

    precondition {
      condition     = endswith(local.validation_option.resource_record_name, ".${var.hostname}.")
      error_message = "The ACM validation record name must end in the hostname and a dot."
    }

    precondition {
      condition     = endswith(local.validation_option.resource_record_value, ".acm-validations.aws.")
      error_message = "The ACM validation record value must end in .acm-validations.aws."
    }
  }
}

resource "aws_acm_certificate_validation" "api" {
  count = local.regional ? 1 : 0

  certificate_arn         = aws_acm_certificate.api[0].arn
  validation_record_fqdns = [cloudflare_record.validation.hostname]

  timeouts {
    create = "45m"
  }
}

resource "aws_apigatewayv2_domain_name" "api" {
  count = var.custom_domain_enabled ? 1 : 0

  domain_name = var.hostname
  tags        = local.tags

  domain_name_configuration {
    certificate_arn = aws_acm_certificate_validation.api[0].certificate_arn
    endpoint_type   = "REGIONAL"
    security_policy = "TLS_1_2"
  }
}

resource "aws_apigatewayv2_api_mapping" "api" {
  count = var.custom_domain_enabled ? 1 : 0

  api_id      = var.api_id
  domain_name = aws_apigatewayv2_domain_name.api[0].id
  stage       = var.stage_name
}

resource "cloudflare_record" "api" {
  count = var.custom_domain_enabled || var.edge_dns_enabled ? 1 : 0

  zone_id = data.cloudflare_zone.main.id
  name    = trimsuffix(var.hostname, ".${var.zone_name}")
  type    = "CNAME"
  content = var.edge_dns_enabled ? var.edge_target : aws_apigatewayv2_domain_name.api[0].domain_name_configuration[0].target_domain_name
  ttl     = 300
  proxied = false

  # The name must never point at a domain with no mapping.
  depends_on = [aws_apigatewayv2_api_mapping.api]
}

# "ignore": ACM stops publishing once a certificate expires, so "notBreaching" would clear the alarm just then,
# and "breaching" would raise it before the first value arrives.
resource "aws_cloudwatch_metric_alarm" "certificate_expiry" {
  count = local.regional ? 1 : 0

  alarm_name          = "${var.project}-${var.environment}-certificate-expiry"
  namespace           = "AWS/CertificateManager"
  metric_name         = "DaysToExpiry"
  dimensions          = { CertificateArn = aws_acm_certificate.api[0].arn }
  statistic           = "Minimum"
  period              = 86400
  evaluation_periods  = 1
  comparison_operator = "LessThanThreshold"
  threshold           = 30
  treat_missing_data  = "ignore"
  alarm_actions       = [var.alarm_topic_arn]
  tags                = local.tags
}

resource "aws_acm_certificate" "edge" {
  region                    = local.edge_region
  domain_name               = var.api_hostname
  subject_alternative_names = [var.site_hostname]
  validation_method         = "DNS"
  tags                      = local.tags

  lifecycle {
    create_before_destroy = true
  }
}

# Relative to the zone, as an import would store it.
resource "cloudflare_record" "site_validation" {
  zone_id = var.zone_id
  name    = trimsuffix(trimsuffix(local.site_validation.resource_record_name, "."), ".${var.zone_name}")
  type    = local.site_validation.resource_record_type
  content = trimsuffix(local.site_validation.resource_record_value, ".")
  ttl     = 300
  proxied = false

  # ACM's values are unknown in the first plan, so these are checked at apply, before the write.
  lifecycle {
    precondition {
      condition     = local.site_validation.resource_record_type == "CNAME"
      error_message = "The ACM validation record must be a CNAME."
    }

    precondition {
      condition     = endswith(local.site_validation.resource_record_name, ".${var.site_hostname}.")
      error_message = "The ACM validation record name must end in the hostname and a dot."
    }

    precondition {
      condition     = endswith(local.site_validation.resource_record_value, ".acm-validations.aws.")
      error_message = "The ACM validation record value must end in .acm-validations.aws."
    }
  }
}

# Fails if ACM ever wants another record for the API hostname than the one modules/domain has.
resource "aws_acm_certificate_validation" "edge" {
  region                  = local.edge_region
  certificate_arn         = aws_acm_certificate.edge.arn
  validation_record_fqdns = [var.api_validation_fqdn, cloudflare_record.site_validation.hostname]

  timeouts {
    create = "45m"
  }
}

# The API's own CNAME stays in modules/domain, so that switching it is an update and not a new record.
resource "cloudflare_record" "site" {
  zone_id = var.zone_id
  name    = trimsuffix(var.site_hostname, ".${var.zone_name}")
  type    = "CNAME"
  content = aws_cloudfront_distribution.main.domain_name
  ttl     = 300
  proxied = false
}

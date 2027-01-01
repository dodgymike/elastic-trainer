locals {
  prefix = "${var.project}-${var.environment}-"

  tags = {
    project     = var.project
    environment = var.environment
  }

  # CloudFront takes its certificate and web ACL only from here.
  edge_region = "us-east-1"

  security_headers = "67f7725c-6f97-4210-82d7-5512b31e9d03"

  # The codes that CloudFront caches without being asked to.
  cached_errors = [404, 414, 500, 501, 502, 503, 504]

  secret_versions = [
    for v in [var.origin_secret_version, var.origin_secret_also_accepted] : tostring(v) if v != null
  ]

  site_validation = one([for o in aws_acm_certificate.edge.domain_validation_options : o if o.domain_name == var.site_hostname])

  # AWS's managed policies: the free plan has no custom ones. The ids are the same in every account.
  caching_disabled              = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"
  caching_optimized             = "658327ea-f89d-4fab-a63d-7e88639e58f6"
  all_viewer_except_host_header = "b689b0a8-53d0-40ab-baf2-68738e2966ac"
}

resource "random_password" "origin" {
  for_each = toset(local.secret_versions)

  length  = 64
  special = false
}

# No access logs of any kind: the privacy notice says that IP addresses are not stored.
resource "aws_cloudfront_distribution" "main" {
  comment             = "${local.prefix}edge"
  enabled             = true
  is_ipv6_enabled     = false # IPv4 only
  http_version        = "http2and3"
  aliases             = [var.api_hostname, var.site_hostname]
  default_root_object = "index.html"
  web_acl_id          = aws_wafv2_web_acl.edge.arn
  tags                = local.tags

  # The API's default address, not its custom domain, which goes away.
  origin {
    origin_id   = "api"
    domain_name = trimprefix(var.api_endpoint, "https://")

    custom_origin_config {
      http_port              = 80
      https_port             = 443
      origin_protocol_policy = "https-only"
      origin_ssl_protocols   = ["TLSv1.2"]
      origin_read_timeout    = 30
    }

    # CloudFront replaces any header of this name that a caller sends.
    custom_header {
      name  = "X-Origin-Verify"
      value = random_password.origin[tostring(var.origin_secret_version)].result
    }
  }

  origin {
    origin_id                = "site"
    domain_name              = aws_s3_bucket.site.bucket_regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.site.id
  }

  # Every API route, health included.
  ordered_cache_behavior {
    path_pattern             = "/v1/*"
    target_origin_id         = "api"
    allowed_methods          = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
    cached_methods           = ["GET", "HEAD"]
    viewer_protocol_policy   = "https-only"
    cache_policy_id          = local.caching_disabled
    origin_request_policy_id = local.all_viewer_except_host_header
    compress                 = false
  }

  default_cache_behavior {
    target_origin_id       = "site"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    viewer_protocol_policy = "redirect-to-https"
    cache_policy_id        = local.caching_optimized
    compress               = true

    # For error replies: the response function doesn't run on those.
    response_headers_policy_id = local.security_headers

    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.request.arn
    }

    function_association {
      event_type   = "viewer-response"
      function_arn = aws_cloudfront_function.response.arn
    }
  }

  # One caller's error is never kept for the next. No page or code is set: that would change the API's replies too.
  dynamic "custom_error_response" {
    for_each = local.cached_errors

    content {
      error_code            = custom_error_response.value
      error_caching_min_ttl = 0
    }
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    acm_certificate_arn      = aws_acm_certificate_validation.edge.certificate_arn
    ssl_support_method       = "sni-only"
    minimum_protocol_version = "TLSv1.2_2021"
  }
}

# While it exists, CloudFront refuses to delete the distribution or take away its web ACL.
resource "aws_pricingplanmanager_subscription" "free" {
  plan_family   = "CloudFront"
  plan_tier     = "FREE"
  resource_arns = [aws_cloudfront_distribution.main.arn, aws_wafv2_web_acl.edge.arn]
}

resource "aws_cloudfront_function" "request" {
  name    = "${local.prefix}site-request"
  runtime = "cloudfront-js-2.0"
  publish = true
  code    = templatefile("${path.module}/functions/request.js.tftpl", { site_hostname = var.site_hostname })
}

resource "aws_cloudfront_function" "response" {
  name    = "${local.prefix}site-response"
  runtime = "cloudfront-js-2.0"
  publish = true
  code    = file("${path.module}/functions/response.js")
}

# Plan-only tests with mock providers: no AWS or Cloudflare calls and no token.
mock_provider "aws" {
  override_during = plan

  override_resource {
    target = aws_acm_certificate.edge
    values = {
      arn = "arn:aws:acm:us-east-1::certificate/test"
      domain_validation_options = [
        {
          domain_name           = "api.trainer-dev.example.com"
          resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
          resource_record_type  = "CNAME"
          resource_record_value = "_7d1ef0.zz.acm-validations.aws."
        },
        {
          domain_name           = "trainer.example.com"
          resource_record_name  = "_5a5a5a.trainer.example.com."
          resource_record_type  = "CNAME"
          resource_record_value = "_6b6b6b.zz.acm-validations.aws."
        },
      ]
    }
  }
  override_resource {
    target = aws_acm_certificate_validation.edge
    values = { certificate_arn = "arn:aws:acm:us-east-1::certificate/test" }
  }
  override_resource {
    target = aws_cloudfront_distribution.main
    values = { arn = "arn:aws:cloudfront:::distribution/test", domain_name = "dtest.cloudfront.net" }
  }
  override_resource {
    target = aws_cloudfront_function.request
    values = { arn = "arn:aws:cloudfront:::function/request" }
  }
  override_resource {
    target = aws_cloudfront_function.response
    values = { arn = "arn:aws:cloudfront:::function/response" }
  }
  override_resource {
    target = aws_cloudfront_origin_access_control.site
    values = { id = "oac-id" }
  }
  override_resource {
    target = aws_wafv2_web_acl.edge
    values = { arn = "arn:aws:wafv2:us-east-1::global/webacl/test" }
  }
  override_resource {
    target = aws_s3_bucket.site
    values = { id = "bucket-id", arn = "arn:aws:s3:::bucket-id", bucket_regional_domain_name = "bucket-id.s3.eu-west-1.amazonaws.com" }
  }
}

mock_provider "cloudflare" {
  override_during = plan

  override_resource {
    target = cloudflare_record.site_validation
    values = { hostname = "site-validation.example.com" }
  }
}

mock_provider "random" {
  override_during = plan

  mock_resource "random_password" {
    defaults = { result = "made-up" }
  }
}

variables {
  project             = "elastic-trainer"
  environment         = "dev"
  zone_name           = "example.com"
  zone_id             = "zone-id"
  api_hostname        = "api.trainer-dev.example.com"
  site_hostname       = "trainer.example.com"
  api_endpoint        = "https://apitest.execute-api.eu-west-1.amazonaws.com"
  api_validation_fqdn = "api-validation.example.com"
}

# Fails closed: any resource that is not listed, such as a log delivery, a logging configuration or a zone ruleset.
run "declared_resources" {
  command = plan

  assert {
    condition = var.environment == "dev" && (
      sort([for m in regexall("(?m)^\\s*resource\\s+\"([^\"]+)\"\\s+\"([^\"]+)\"", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : "${m[0]}.${m[1]}"]) == sort([
        "aws_acm_certificate.edge", "aws_acm_certificate_validation.edge", "aws_cloudfront_distribution.main",
        "aws_cloudfront_function.request", "aws_cloudfront_function.response", "aws_cloudfront_origin_access_control.site",
        "aws_pricingplanmanager_subscription.free", "aws_s3_bucket.site", "aws_s3_bucket_policy.site",
        "aws_s3_bucket_public_access_block.site", "aws_s3_bucket_server_side_encryption_configuration.site",
        "aws_wafv2_web_acl.edge", "cloudflare_record.site", "cloudflare_record.site_validation", "random_password.origin",
      ])
    )
    error_message = "A resource was added or removed."
  }

  assert {
    condition = var.environment == "dev" && (
      length(fileset(".", "*.tf.json")) == 0 &&
      length(regexall("(?m)^\\s*(module|data|provider|provisioner|import|moved|removed)\\b", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "JSON config, or a module, data source, provider or similar block found."
  }

  # Features the free plan refuses, and anything that would store a caller's address.
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^\\s*(forwarded_values|logging_config|custom_response|rule_group_reference_statement|managed_rule_group_statement|regex_\\w+|single_header|origin_group|origin_shield|s3_origin_config|realtime_log_config_arn|key_value_store_associations|response_page_path|response_code)\\b", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0 &&
      length(regexall("console\\.", join("\n", [for f in fileset("functions", "*") : file("functions/${f}")]))) == 0
    )
    error_message = "A feature outside the free plan, or logging, was found."
  }

  assert {
    condition = var.environment == "dev" && alltrue([
      for p in ["hashicorp/aws", "cloudflare/cloudflare", "hashicorp/random"] :
      length(distinct(regexall("\"h1:[A-Za-z0-9+/]{43}=\"", regex("(?ms)^provider \"registry\\.terraform\\.io/${p}\" \\{.*?^\\}", file(".terraform.lock.hcl"))))) == 4
    ])
    error_message = "Each provider needs 4 h1 hashes in the lock file."
  }

  assert {
    condition     = var.environment == "dev" && length(regexall("(?ms)^output \"origin_secrets\" \\{[^}]*^  sensitive = true$", file("outputs.tf"))) == 1
    error_message = "The origin secrets' output must be sensitive."
  }
}

run "distribution" {
  command = plan

  assert {
    condition = (
      aws_cloudfront_distribution.main.enabled && !aws_cloudfront_distribution.main.is_ipv6_enabled &&
      sort(aws_cloudfront_distribution.main.aliases) == sort(["api.trainer-dev.example.com", "trainer.example.com"]) &&
      aws_cloudfront_distribution.main.web_acl_id == "arn:aws:wafv2:us-east-1::global/webacl/test" &&
      jsonencode(aws_cloudfront_distribution.main.tags) == jsonencode({ environment = "dev", project = "elastic-trainer" }) &&
      length(aws_cloudfront_distribution.main.logging_config) == 0
    )
    error_message = "The distribution is wrong, or it logs."
  }

  assert {
    condition = jsonencode([for b in aws_cloudfront_distribution.main.ordered_cache_behavior : [
      b.path_pattern, b.target_origin_id, b.viewer_protocol_policy, b.cache_policy_id, b.origin_request_policy_id,
      length(b.allowed_methods), length(b.function_association),
      ]]) == jsonencode([[
      "/v1/*", "api", "https-only", "4135ea2d-6df8-44a3-9df3-4b5a84be39ad", "b689b0a8-53d0-40ab-baf2-68738e2966ac", 7, 0,
    ]])
    error_message = "Every /v1/ path must go to the API, uncached."
  }

  # Without the request function, the API's hostname would get site files.
  assert {
    condition = jsonencode([for b in aws_cloudfront_distribution.main.default_cache_behavior : [
      b.target_origin_id, b.viewer_protocol_policy, b.cache_policy_id, b.response_headers_policy_id, sort(b.allowed_methods),
      { for a in b.function_association : a.event_type => a.function_arn },
      ]]) == jsonencode([[
      "site", "redirect-to-https", "658327ea-f89d-4fab-a63d-7e88639e58f6", "67f7725c-6f97-4210-82d7-5512b31e9d03", ["GET", "HEAD"],
      { viewer-request = "arn:aws:cloudfront:::function/request", viewer-response = "arn:aws:cloudfront:::function/response" },
    ]])
    error_message = "The default behaviour is wrong."
  }

  assert {
    condition = jsonencode({ for o in nonsensitive(aws_cloudfront_distribution.main.origin) : nonsensitive(o.origin_id) => nonsensitive([
      o.domain_name, o.origin_access_control_id == null ? "" : o.origin_access_control_id,
      [for c in o.custom_origin_config : c.origin_protocol_policy], [for h in o.custom_header : [h.name, h.value]],
      ]) }) == jsonencode({
      api  = ["apitest.execute-api.eu-west-1.amazonaws.com", "", ["https-only"], [["X-Origin-Verify", "made-up"]]]
      site = ["bucket-id.s3.eu-west-1.amazonaws.com", "oac-id", [], []]
    })
    error_message = "An origin is wrong."
  }

  assert {
    condition = jsonencode([for c in aws_cloudfront_distribution.main.viewer_certificate : [
      c.acm_certificate_arn, c.ssl_support_method, c.minimum_protocol_version,
    ]]) == jsonencode([["arn:aws:acm:us-east-1::certificate/test", "sni-only", "TLSv1.2_2021"]])
    error_message = "The viewer certificate is wrong."
  }

  assert {
    condition = (
      aws_pricingplanmanager_subscription.free.plan_family == "CloudFront" &&
      aws_pricingplanmanager_subscription.free.plan_tier == "FREE" &&
      sort(aws_pricingplanmanager_subscription.free.resource_arns) == sort(["arn:aws:cloudfront:::distribution/test", "arn:aws:wafv2:us-east-1::global/webacl/test"])
    )
    error_message = "The plan must be FREE, for the distribution and the web ACL only."
  }
}

# A cached error would be served to other people. The list is AWS's, of the codes cached without being asked to.
run "errors_are_not_cached" {
  command = plan

  assert {
    condition = jsonencode({ for e in aws_cloudfront_distribution.main.custom_error_response : e.error_code => e.error_caching_min_ttl }) == jsonencode({
      for code in [404, 414, 500, 501, 502, 503, 504] : code => 0
    })
    error_message = "Each code that CloudFront caches by itself must have a TTL of 0."
  }

  assert {
    condition = alltrue([
      for e in aws_cloudfront_distribution.main.custom_error_response :
      (e.response_code == null || e.response_code == 0) && (e.response_page_path == null || e.response_page_path == "")
    ])
    error_message = "No response page or code may be set: it would replace the API's own replies."
  }
}

run "web_acl" {
  command = plan

  assert {
    condition = (
      aws_wafv2_web_acl.edge.region == "us-east-1" && aws_wafv2_web_acl.edge.scope == "CLOUDFRONT" &&
      length(aws_wafv2_web_acl.edge.default_action[0].allow) == 1 && length(aws_wafv2_web_acl.edge.default_action[0].block) == 0 &&
      length(aws_wafv2_web_acl.edge.rule) == 1
    )
    error_message = "The web ACL must allow by default and have one rule."
  }

  assert {
    condition = jsonencode([for r in aws_wafv2_web_acl.edge.rule : [
      length(r.action[0].block), r.statement[0].rate_based_statement[0].aggregate_key_type,
      r.statement[0].rate_based_statement[0].evaluation_window_sec, r.statement[0].rate_based_statement[0].limit,
    ]]) == jsonencode([[1, "IP", 300, 60]])
    error_message = "The rate rule must block over 60 requests per address in 5 minutes."
  }

  # Refresh, logout and results must never be here.
  assert {
    condition = jsonencode([for r in aws_wafv2_web_acl.edge.rule : [
      for s in r.statement[0].rate_based_statement[0].scope_down_statement[0].and_statement[0].statement[1].or_statement[0].statement : [
        s.byte_match_statement[0].search_string, s.byte_match_statement[0].positional_constraint,
        length(s.byte_match_statement[0].field_to_match[0].uri_path),
        { for t in s.byte_match_statement[0].text_transformation : t.priority => t.type },
      ]
      ]]) == jsonencode([[
      for p in ["/v1/auth/google", "/v1/auth/nonce", "/v1/web/session"] : [p, "EXACTLY", 1, { "0" = "URL_DECODE", "1" = "NORMALIZE_PATH" }]
    ]])
    error_message = "The rate rule must count exactly the sign-in calls."
  }

  # GET /v1/web/session is a check on every page load.
  assert {
    condition = jsonencode([for r in aws_wafv2_web_acl.edge.rule : [
      for s in r.statement[0].rate_based_statement[0].scope_down_statement[0].and_statement : [
        length(s.statement), s.statement[0].byte_match_statement[0].search_string,
        s.statement[0].byte_match_statement[0].positional_constraint,
        length(s.statement[0].byte_match_statement[0].field_to_match[0].method),
      ]
    ]]) == jsonencode([[[2, "POST", "EXACTLY", 1]]])
    error_message = "The rate rule must count POST only."
  }

  assert {
    condition = (
      [for v in aws_wafv2_web_acl.edge.visibility_config : v.sampled_requests_enabled] == [false] &&
      flatten([for r in aws_wafv2_web_acl.edge.rule : [for v in r.visibility_config : v.sampled_requests_enabled]]) == [false]
    )
    error_message = "Sampled requests hold IP addresses and must be off."
  }
}

run "site_bucket" {
  command = plan

  assert {
    condition = (
      aws_s3_bucket.site.bucket_prefix == "elastic-trainer-dev-site-" &&
      aws_s3_bucket_public_access_block.site.bucket == "bucket-id" &&
      aws_s3_bucket_public_access_block.site.block_public_acls && aws_s3_bucket_public_access_block.site.block_public_policy &&
      aws_s3_bucket_public_access_block.site.ignore_public_acls && aws_s3_bucket_public_access_block.site.restrict_public_buckets &&
      [for r in aws_s3_bucket_server_side_encryption_configuration.site.rule : r.apply_server_side_encryption_by_default[0].sse_algorithm] == ["AES256"]
    )
    error_message = "The bucket must be private and encrypted."
  }

  assert {
    condition = jsonencode([for s in jsondecode(aws_s3_bucket_policy.site.policy).Statement : s if s.Effect == "Allow"]) == jsonencode([{
      Action    = "s3:GetObject"
      Condition = { StringEquals = { "AWS:SourceArn" = "arn:aws:cloudfront:::distribution/test" } }
      Effect    = "Allow"
      Principal = { Service = "cloudfront.amazonaws.com" }
      Resource  = "arn:aws:s3:::bucket-id/*"
      Sid       = "Distribution"
    }])
    error_message = "Only this distribution may read the bucket."
  }

  assert {
    condition = (
      aws_cloudfront_origin_access_control.site.signing_behavior == "always" &&
      aws_cloudfront_origin_access_control.site.signing_protocol == "sigv4" &&
      aws_cloudfront_origin_access_control.site.origin_access_control_origin_type == "s3"
    )
    error_message = "The origin access control is wrong."
  }
}

run "certificate_and_dns" {
  command = plan

  assert {
    condition = (
      aws_acm_certificate.edge.region == "us-east-1" && aws_acm_certificate_validation.edge.region == "us-east-1" &&
      aws_acm_certificate.edge.domain_name == "api.trainer-dev.example.com" &&
      aws_acm_certificate.edge.subject_alternative_names == toset(["trainer.example.com"]) &&
      aws_acm_certificate_validation.edge.validation_record_fqdns == toset(["api-validation.example.com", "site-validation.example.com"])
    )
    error_message = "The certificate or its waiter is wrong."
  }

  assert {
    condition = jsonencode([for r in [cloudflare_record.site, cloudflare_record.site_validation] : [r.zone_id, r.name, r.type, r.content, r.proxied, r.ttl]]) == jsonencode([
      ["zone-id", "trainer", "CNAME", "dtest.cloudfront.net", false, 300],
      ["zone-id", "_5a5a5a.trainer", "CNAME", "_6b6b6b.zz.acm-validations.aws", false, 300],
    ])
    error_message = "A record is wrong or not DNS-only."
  }

  assert {
    condition = (
      output.distribution_domain_name == "dtest.cloudfront.net" &&
      output.api_validation_option.resource_record_name == "_3f9abc.api.trainer-dev.example.com."
    )
    error_message = "An output is wrong."
  }
}

run "functions" {
  command = plan

  assert {
    condition = (
      aws_cloudfront_function.request.publish && aws_cloudfront_function.response.publish &&
      length(regexall("host === 'trainer\\.example\\.com'", aws_cloudfront_function.request.code)) == 1 &&
      aws_cloudfront_function.response.code == file("functions/response.js")
    )
    error_message = "A function is wrong."
  }
}

run "one_secret" {
  command = plan

  assert {
    condition     = keys(random_password.origin) == ["1"] && random_password.origin["1"].length == 64 && length(nonsensitive(output.origin_secrets)) == 1
    error_message = "There must be one secret of 64 characters."
  }
}

# The one CloudFront sends comes first.
run "two_secrets_in_a_rotation" {
  command = plan

  variables {
    origin_secret_version       = 2
    origin_secret_also_accepted = 1
  }

  override_resource {
    override_during = plan
    target          = random_password.origin["1"]
    values          = { result = "made-up-1" }
  }
  override_resource {
    override_during = plan
    target          = random_password.origin["2"]
    values          = { result = "made-up-2" }
  }

  assert {
    condition     = nonsensitive(output.origin_secrets) == ["made-up-2", "made-up-1"]
    error_message = "The secrets are in the wrong order."
  }

  assert {
    condition     = flatten([for o in nonsensitive(aws_cloudfront_distribution.main.origin) : [for h in o.custom_header : nonsensitive(h.value)]]) == ["made-up-2"]
    error_message = "CloudFront must send the version in origin_secret_version."
  }
}

run "secret_version_zero" {
  command = plan

  variables {
    origin_secret_version = 0
  }

  expect_failures = [var.origin_secret_version]
}

run "same_secret_version_twice" {
  command = plan

  variables {
    origin_secret_also_accepted = 1
  }

  expect_failures = [var.origin_secret_also_accepted]
}

run "limit_too_low" {
  command = plan

  variables {
    sign_in_limit = 9
  }

  expect_failures = [var.sign_in_limit]
}

run "endpoint_is_the_custom_domain" {
  command = plan

  variables {
    api_endpoint = "https://api.trainer-dev.example.com"
  }

  expect_failures = [var.api_endpoint]
}

run "same_hostname_twice" {
  command = plan

  variables {
    site_hostname = "api.trainer-dev.example.com"
  }

  expect_failures = [var.site_hostname]
}

run "validation_record_elsewhere" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.edge
    values = {
      arn = "arn:aws:acm:us-east-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "trainer.example.com"
        resource_record_name  = "_5a5a5a.trainer.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_6b6b6b.evil.test."
      }]
    }
  }

  expect_failures = [cloudflare_record.site_validation]
}

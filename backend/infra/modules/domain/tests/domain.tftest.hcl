# Plan-only tests with mock providers: no AWS or Cloudflare calls and no token.
mock_provider "aws" {
  override_during = plan

  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-1" }
  }
  # Lower case, with trailing dots.
  override_resource {
    target = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }
  override_resource {
    target = aws_apigatewayv2_domain_name.api
    values = {
      id                        = "domain-id"
      domain_name_configuration = { target_domain_name = "d-target.execute-api.eu-west-1.amazonaws.com" }
    }
  }
  override_resource {
    target = aws_apigatewayv2_api_mapping.api
    values = { id = "mapping-id" }
  }
}

mock_provider "cloudflare" {
  override_during = plan

  override_data {
    target = data.cloudflare_zone.main
    values = { id = "zone-id" }
  }
  override_resource {
    target = cloudflare_record.validation
    values = { hostname = "validation-record.example.com" }
  }
  override_resource {
    target = cloudflare_record.api
    values = { hostname = "api-record.example.com" }
  }
}

variables {
  project         = "elastic-trainer"
  environment     = "dev"
  hostname        = "api.trainer-dev.example.com"
  zone_name       = "example.com"
  api_id          = "api-id"
  stage_name      = "$default"
  alarm_topic_arn = "arn:aws:sns:eu-west-1::alarms"
}

# Source checks: what a plan cannot show. Terraform requires each assert to name an object, hence var.environment.
# Whole header lines are compared, so unusual quoting, spacing or a trailing comment fails too.
run "declared_blocks" {
  command = plan
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(regexall("(?m)^[ \t]*resource\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])))) == jsonencode(sort([
        "resource \"aws_acm_certificate\" \"api\" {",
        "resource \"aws_acm_certificate_validation\" \"api\" {",
        "resource \"aws_apigatewayv2_api_mapping\" \"api\" {",
        "resource \"aws_apigatewayv2_domain_name\" \"api\" {",
        "resource \"aws_cloudwatch_metric_alarm\" \"certificate_expiry\" {",
        "resource \"cloudflare_record\" \"api\" {",
        "resource \"cloudflare_record\" \"validation\" {",
      ]))
    )
    error_message = "A resource was added, removed or written unusually."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(regexall("(?m)^[ \t]*data\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])))) == jsonencode(sort([
        "data \"aws_region\" \"current\" {}",
        "data \"cloudflare_zone\" \"main\" {",
      ]))
    )
    error_message = "A data source was added, removed or written unusually."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(regexall("(?m)^[ \t]*variable\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])))) == jsonencode(sort([
        "variable \"alarm_topic_arn\" {",
        "variable \"api_id\" {",
        "variable \"custom_domain_enabled\" {",
        "variable \"edge_dns_enabled\" {",
        "variable \"edge_target\" {",
        "variable \"edge_validation_option\" {",
        "variable \"environment\" {",
        "variable \"hostname\" {",
        "variable \"project\" {",
        "variable \"stage_name\" {",
        "variable \"zone_name\" {",
      ])) &&
      jsonencode(sort(regexall("(?m)^[ \t]*output\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])))) == jsonencode(sort([
        "output \"api_mapping_id\" {",
        "output \"certificate_arn\" {",
        "output \"cname_target\" {",
        "output \"hostname\" {",
        "output \"url\" {",
        "output \"validation_fqdn\" {",
        "output \"zone_id\" {",
      ]))
    )
    error_message = "A variable or output was added, removed or written unusually."
  }
  # Fails closed: any Cloudflare type but these two, or any provider but these two.
  assert {
    condition = var.environment == "dev" && (
      alltrue([for l in regexall("(?m)^[ \t]*resource\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : can(regex("^resource \"(aws_[a-z0-9_]+|cloudflare_record)\" \"[a-z0-9_]+\" \\{", l))]) &&
      alltrue([for l in regexall("(?m)^[ \t]*data\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)])) : can(regex("^data \"(aws_region|cloudflare_zone)\" \"[a-z0-9_]+\" \\{", l))])
    )
    error_message = "Only cloudflare_record resources and cloudflare_zone data sources are allowed from Cloudflare."
  }
  # A block comment or byte-order mark could hide a header from the line checks, so neither is allowed.
  assert {
    condition = var.environment == "dev" && (
      length(regexall("/\\*|\\x{FEFF}", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "Block comment or byte-order mark found."
  }
  assert {
    condition = var.environment == "dev" && (
      length(fileset(".", "*.tf.json")) == 0 &&
      length(regexall("(?m)^[ \t]*(module|provider|provisioner|import|moved|removed|check|ephemeral|action|dynamic|backend|cloud)\\b", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "JSON config, or a module, provider, provisioner, import, moved, removed, backend or similar block found."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^[ \t]*default[ \t]*=", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 4
    )
    error_message = "Only custom_domain_enabled and the three edge variables may have a default."
  }
}

run "source_safety" {
  command = plan

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?i)ignore_changes", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "ignore_changes must not appear: it would hide drift."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?i)(token|api_?key|api_user_service_key)", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 0
    )
    error_message = "No token or API key variable or argument is allowed."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^    prevent_destroy[ \t]*=[ \t]*true[ \t]*$", regex("(?ms)^  lifecycle \\{.*?^  \\}", regex("(?ms)^resource \"cloudflare_record\" \"validation\" \\{.*?^\\}", file("main.tf"))))) == 1
    )
    error_message = "The validation record must have prevent_destroy."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^    create_before_destroy[ \t]*=[ \t]*true[ \t]*$", regex("(?ms)^  lifecycle \\{.*?^  \\}", regex("(?ms)^resource \"aws_acm_certificate\" \"api\" \\{.*?^\\}", file("main.tf"))))) == 1
    )
    error_message = "The certificate must have create_before_destroy."
  }
  # The waiter passes the certificate ARN through, so only the source shows which one the domain uses.
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^    certificate_arn[ \t]*=[ \t]*aws_acm_certificate_validation\\.api\\[0\\]\\.certificate_arn[ \t]*$", regex("(?ms)^resource \"aws_apigatewayv2_domain_name\" \"api\" \\{.*?^\\}", file("main.tf")))) == 1
    )
    error_message = "The domain must take the certificate ARN from the waiter."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^  depends_on[ \t]*=[ \t]*\\[aws_apigatewayv2_api_mapping\\.api\\][ \t]*$", regex("(?ms)^resource \"cloudflare_record\" \"api\" \\{.*?^\\}", file("main.tf")))) == 1
    )
    error_message = "The CNAME must wait for the mapping."
  }
  # Full argument lists, by first word of each line. A new argument or nested block fails.
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"cloudflare_record\" \"validation\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "zone_id", "name", "type", "content", "ttl", "proxied", "lifecycle", "prevent_destroy",
        "precondition", "condition", "error_message", "precondition", "condition", "error_message",
        "precondition", "condition", "error_message",
      ]))
    )
    error_message = "The validation record gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"cloudflare_record\" \"api\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "zone_id", "name", "type", "content", "ttl", "proxied", "depends_on",
      ]))
    )
    error_message = "The CNAME gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"aws_acm_certificate\" \"api\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "domain_name", "validation_method", "tags", "lifecycle", "create_before_destroy",
        "precondition", "condition", "error_message",
      ]))
    )
    error_message = "The certificate gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^data \"cloudflare_zone\" \"main\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "data", "name",
      ]))
    )
    error_message = "The zone lookup gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"aws_cloudwatch_metric_alarm\" \"certificate_expiry\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "alarm_actions", "alarm_name", "comparison_operator", "dimensions", "evaluation_periods",
        "metric_name", "namespace", "period", "statistic", "tags", "threshold", "treat_missing_data",
      ]))
    )
    error_message = "The alarm gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"aws_acm_certificate_validation\" \"api\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "certificate_arn", "validation_record_fqdns", "timeouts", "create",
      ]))
    )
    error_message = "The certificate waiter gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"aws_apigatewayv2_domain_name\" \"api\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "domain_name", "tags", "domain_name_configuration", "certificate_arn", "endpoint_type", "security_policy",
      ]))
    )
    error_message = "The domain gained or lost an argument."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(sort(flatten(regexall("(?m)^[ \t]*([A-Za-z0-9_-]+)", regex("(?ms)^resource \"aws_apigatewayv2_api_mapping\" \"api\" \\{.*?^\\}", file("main.tf")))))) == jsonencode(sort([
        "resource", "count", "api_id", "domain_name", "stage",
      ]))
    )
    error_message = "The mapping gained or lost an argument."
  }
}

run "provider_versions_and_lock" {
  command = plan

  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^[ \t]*required_providers\\b", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 1 &&
      length(regexall("(?m)^[ \t]*source[ \t]*=", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == 2 &&
      length(regexall("aws = \\{\\s*source\\s*=\\s*\"hashicorp/aws\"\\s*version\\s*=\\s*\"~> 6\\.75\"\\s*\\}", file("versions.tf"))) == 1 &&
      length(regexall("cloudflare = \\{\\s*source\\s*=\\s*\"cloudflare/cloudflare\"\\s*version\\s*=\\s*\"~> 4\\.52\"\\s*\\}", file("versions.tf"))) == 1
    )
    error_message = "The provider constraints must be aws ~> 6.75 and cloudflare ~> 4.52."
  }
  assert {
    condition = var.environment == "dev" && (
      jsonencode(regexall("(?m)^[ \t]*required_version\\b.*$", join("\n", [for f in fileset(".", "*.tf") : file(f)]))) == jsonencode(["  required_version = \"~> 1.15\""])
    )
    error_message = "required_version must be ~> 1.15."
  }
  assert {
    condition = var.environment == "dev" && (
      length(regexall("(?m)^provider ", file(".terraform.lock.hcl"))) == 2 &&
      alltrue([for p in ["hashicorp/aws", "cloudflare/cloudflare"] :
        length(distinct(regexall("\"h1:[A-Za-z0-9+/]{43}=\"", regex("(?ms)^provider \"registry\\.terraform\\.io/${p}\" \\{.*?^\\}", file(".terraform.lock.hcl"))))) == 4
      ])
    )
    error_message = "Each provider needs 4 h1 hashes in the lock file."
  }
  assert {
    condition = var.environment == "dev" && (
      alltrue([for p in ["hashicorp/aws", "cloudflare/cloudflare"] :
        length(distinct(regexall("\"zh:[0-9a-f]{64}\"", regex("(?ms)^provider \"registry\\.terraform\\.io/${p}\" \\{.*?^\\}", file(".terraform.lock.hcl"))))) >= 4
      ])
    )
    error_message = "Each provider needs its zh hashes in the lock file."
  }
}

run "dev_certificate_without_domain" {
  command = plan

  assert {
    condition = (
      aws_acm_certificate.api[0].domain_name == "api.trainer-dev.example.com" &&
      aws_acm_certificate.api[0].validation_method == "DNS" &&
      jsonencode(aws_acm_certificate.api[0].tags) == jsonencode({ environment = "dev", project = "elastic-trainer" })
    )
    error_message = "The certificate is wrong."
  }

  assert {
    condition = jsonencode([
      cloudflare_record.validation.zone_id, cloudflare_record.validation.name, cloudflare_record.validation.type,
      cloudflare_record.validation.content, cloudflare_record.validation.proxied, cloudflare_record.validation.ttl,
    ]) == jsonencode(["zone-id", "_3f9abc.api.trainer-dev", "CNAME", "_7d1ef0.zz.acm-validations.aws", false, 300])
    error_message = "The validation record is wrong."
  }

  assert {
    condition     = data.cloudflare_zone.main.name == "example.com"
    error_message = "The wrong zone is looked up."
  }

  assert {
    condition = (
      aws_acm_certificate_validation.api[0].certificate_arn == "arn:aws:acm:eu-west-1::certificate/test" &&
      jsonencode(aws_acm_certificate_validation.api[0].validation_record_fqdns) == jsonencode(["validation-record.example.com"]) &&
      aws_acm_certificate_validation.api[0].timeouts.create == "45m"
    )
    error_message = "The certificate waiter is wrong."
  }

  # can(), not length(): a failing length() on this record crashes Terraform 1.15.8 instead of reporting.
  assert {
    condition = (
      length(aws_apigatewayv2_domain_name.api[*].id) == 0 &&
      length(aws_apigatewayv2_api_mapping.api[*].id) == 0 &&
      !can(cloudflare_record.api[0].name) &&
      output.api_mapping_id == null
    )
    error_message = "The domain, mapping and CNAME must be off by default."
  }

  assert {
    condition = jsonencode([
      output.hostname, output.url, output.certificate_arn,
    ]) == jsonencode(["api.trainer-dev.example.com", "https://api.trainer-dev.example.com", "arn:aws:acm:eu-west-1::certificate/test"])
    error_message = "An output is wrong."
  }

  assert {
    condition = jsonencode({
      alarm_name          = aws_cloudwatch_metric_alarm.certificate_expiry[0].alarm_name
      namespace           = aws_cloudwatch_metric_alarm.certificate_expiry[0].namespace
      metric_name         = aws_cloudwatch_metric_alarm.certificate_expiry[0].metric_name
      dimensions          = aws_cloudwatch_metric_alarm.certificate_expiry[0].dimensions
      statistic           = aws_cloudwatch_metric_alarm.certificate_expiry[0].statistic
      period              = aws_cloudwatch_metric_alarm.certificate_expiry[0].period
      evaluation_periods  = aws_cloudwatch_metric_alarm.certificate_expiry[0].evaluation_periods
      comparison_operator = aws_cloudwatch_metric_alarm.certificate_expiry[0].comparison_operator
      threshold           = aws_cloudwatch_metric_alarm.certificate_expiry[0].threshold
      treat_missing_data  = aws_cloudwatch_metric_alarm.certificate_expiry[0].treat_missing_data
      alarm_actions       = aws_cloudwatch_metric_alarm.certificate_expiry[0].alarm_actions
      tags                = aws_cloudwatch_metric_alarm.certificate_expiry[0].tags
      }) == jsonencode({
      alarm_name          = "elastic-trainer-dev-certificate-expiry"
      namespace           = "AWS/CertificateManager"
      metric_name         = "DaysToExpiry"
      dimensions          = { CertificateArn = "arn:aws:acm:eu-west-1::certificate/test" }
      statistic           = "Minimum"
      period              = 86400
      evaluation_periods  = 1
      comparison_operator = "LessThanThreshold"
      threshold           = 30
      treat_missing_data  = "ignore"
      alarm_actions       = ["arn:aws:sns:eu-west-1::alarms"]
      tags                = { environment = "dev", project = "elastic-trainer" }
    })
    error_message = "The certificate expiry alarm is wrong."
  }
}

run "dev_custom_domain" {
  command = plan

  variables {
    custom_domain_enabled = true
  }

  assert {
    condition = (
      length(aws_apigatewayv2_domain_name.api) == 1 &&
      length(aws_apigatewayv2_api_mapping.api) == 1 &&
      length(cloudflare_record.api) == 1
    )
    error_message = "Enabling must create one domain, mapping and CNAME."
  }

  assert {
    condition = (
      aws_apigatewayv2_domain_name.api[0].domain_name == "api.trainer-dev.example.com" &&
      jsonencode(aws_apigatewayv2_domain_name.api[0].tags) == jsonencode({ environment = "dev", project = "elastic-trainer" }) &&
      length(aws_apigatewayv2_domain_name.api[0].domain_name_configuration) == 1 &&
      aws_apigatewayv2_domain_name.api[0].domain_name_configuration[0].endpoint_type == "REGIONAL" &&
      aws_apigatewayv2_domain_name.api[0].domain_name_configuration[0].security_policy == "TLS_1_2" &&
      aws_apigatewayv2_domain_name.api[0].domain_name_configuration[0].certificate_arn == aws_acm_certificate_validation.api[0].certificate_arn &&
      length(aws_apigatewayv2_domain_name.api[0].mutual_tls_authentication) == 0
    )
    error_message = "The domain name is wrong."
  }

  # An unset mapping key is the root mapping.
  assert {
    condition = (
      aws_apigatewayv2_api_mapping.api[0].api_id == "api-id" &&
      aws_apigatewayv2_api_mapping.api[0].stage == "$default" &&
      aws_apigatewayv2_api_mapping.api[0].domain_name == "domain-id" &&
      aws_apigatewayv2_api_mapping.api[0].api_mapping_key == null
    )
    error_message = "The root mapping is wrong."
  }

  assert {
    condition = jsonencode([
      cloudflare_record.api[0].zone_id, cloudflare_record.api[0].name, cloudflare_record.api[0].type,
      cloudflare_record.api[0].content, cloudflare_record.api[0].proxied, cloudflare_record.api[0].ttl,
    ]) == jsonencode(["zone-id", "api.trainer-dev", "CNAME", "d-target.execute-api.eu-west-1.amazonaws.com", false, 300])
    error_message = "The API CNAME is wrong."
  }

  assert {
    condition = jsonencode([
      output.hostname, output.url, output.certificate_arn, output.api_mapping_id,
    ]) == jsonencode(["api.trainer-dev.example.com", "https://api.trainer-dev.example.com", "arn:aws:acm:eu-west-1::certificate/test", "mapping-id"])
    error_message = "An output is wrong."
  }
}

# Prod: only what differs from dev, and the key safety fields.
run "prod_certificate_without_domain" {
  command = plan

  variables {
    environment = "prod"
    hostname    = "api.trainer.example.com"
  }

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer.example.com"
        resource_record_name  = "_3f9abc.api.trainer.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }

  assert {
    condition = (
      aws_acm_certificate.api[0].domain_name == "api.trainer.example.com" &&
      jsonencode(aws_acm_certificate.api[0].tags) == jsonencode({ environment = "prod", project = "elastic-trainer" }) &&
      cloudflare_record.validation.name == "_3f9abc.api.trainer" &&
      cloudflare_record.validation.proxied == false
    )
    error_message = "The prod certificate or validation record is wrong."
  }

  assert {
    condition = (
      length(aws_apigatewayv2_domain_name.api[*].id) == 0 &&
      length(aws_apigatewayv2_api_mapping.api[*].id) == 0 &&
      !can(cloudflare_record.api[0].name)
    )
    error_message = "The domain, mapping and CNAME must be off by default."
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.certificate_expiry[0].alarm_name == "elastic-trainer-prod-certificate-expiry" &&
      aws_cloudwatch_metric_alarm.certificate_expiry[0].treat_missing_data == "ignore" &&
      jsonencode(aws_cloudwatch_metric_alarm.certificate_expiry[0].tags) == jsonencode({ environment = "prod", project = "elastic-trainer" })
    )
    error_message = "The prod alarm is wrong."
  }
}

run "prod_custom_domain" {
  command = plan

  variables {
    environment           = "prod"
    hostname              = "api.trainer.example.com"
    custom_domain_enabled = true
  }

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer.example.com"
        resource_record_name  = "_3f9abc.api.trainer.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }

  override_resource {
    override_during = plan
    target          = aws_apigatewayv2_domain_name.api
    values = {
      id                        = "domain-id"
      domain_name_configuration = { target_domain_name = "d-prod.execute-api.eu-west-1.amazonaws.com" }
    }
  }

  assert {
    condition = (
      aws_apigatewayv2_domain_name.api[0].domain_name == "api.trainer.example.com" &&
      jsonencode(aws_apigatewayv2_domain_name.api[0].tags) == jsonencode({ environment = "prod", project = "elastic-trainer" }) &&
      aws_apigatewayv2_domain_name.api[0].domain_name_configuration[0].security_policy == "TLS_1_2" &&
      cloudflare_record.api[0].name == "api.trainer" &&
      cloudflare_record.api[0].content == "d-prod.execute-api.eu-west-1.amazonaws.com" &&
      cloudflare_record.api[0].proxied == false
    )
    error_message = "The prod domain or CNAME is wrong."
  }
}

# Each precondition alone: only one field differs from the good fixture.
run "validation_record_not_cname" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
        resource_record_type  = "A"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }

  expect_failures = [cloudflare_record.validation]
}

# Same zone, and it ends in the hostname but for the leading dot.
run "validation_record_for_another_hostname" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.oldapi.trainer-dev.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }

  expect_failures = [cloudflare_record.validation]
}

# Ends in acm-validations.aws but for the leading dot.
run "validation_record_value_elsewhere" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.evil-acm-validations.aws."
      }]
    }
  }

  expect_failures = [cloudflare_record.validation]
}

# The good suffix in the middle.
run "validation_record_name_suffix_inside" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.example.com.evil.test."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }

  expect_failures = [cloudflare_record.validation]
}

run "validation_record_value_suffix_inside" {
  command = plan

  override_resource {
    override_during = plan
    target          = aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.example.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws.evil.test."
      }]
    }
  }

  expect_failures = [cloudflare_record.validation]
}

run "wrong_region" {
  command = plan

  override_data {
    target = data.aws_region.current
    values = { region = "eu-west-2" }
  }

  expect_failures = [aws_acm_certificate.api]
}

run "wrong_project" {
  command = plan

  variables {
    project = "other"
  }

  expect_failures = [var.project]
}

run "wrong_environment" {
  command = plan

  variables {
    environment = "staging"
  }

  expect_failures = [var.environment]
}

run "hostname_outside_the_zone" {
  command = plan

  variables {
    hostname = "api.trainer-dev.example.org"
  }

  expect_failures = [var.hostname]
}

run "hostname_another_name" {
  command = plan

  variables {
    hostname = "www.example.com"
  }

  expect_failures = [var.hostname]
}

run "hostname_zone_apex" {
  command = plan

  variables {
    hostname = "example.com"
  }

  expect_failures = [var.hostname]
}

run "hostname_suffix_trick" {
  command = plan

  variables {
    hostname = "api.trainer-dev.example.com.evil.test"
  }

  expect_failures = [var.hostname]
}

run "hostname_upper_case" {
  command = plan

  variables {
    hostname = "API.trainer-dev.example.com"
  }

  expect_failures = [var.hostname]
}

run "hostname_trailing_dot" {
  command = plan

  variables {
    hostname = "api.trainer-dev.example.com."
  }

  expect_failures = [var.hostname]
}

run "hostname_prod_name_in_dev" {
  command = plan

  variables {
    hostname = "api.trainer.example.com"
  }

  expect_failures = [var.hostname]
}

run "hostname_dev_name_in_prod" {
  command = plan

  variables {
    environment = "prod"
    hostname    = "api.trainer-dev.example.com"
  }

  expect_failures = [var.hostname]
}

run "hostname_suffix_trick_in_prod" {
  command = plan

  variables {
    environment = "prod"
    hostname    = "api.trainer.example.com.evil.test"
  }

  expect_failures = [var.hostname]
}

run "zone_name_trailing_dot" {
  command = plan

  variables {
    zone_name = "example.com."
  }

  expect_failures = [var.zone_name]
}

run "zone_name_upper_case" {
  command = plan

  variables {
    zone_name = "Example.com"
  }

  expect_failures = [var.zone_name]
}

run "zone_name_single_label" {
  command = plan

  variables {
    zone_name = "example"
  }

  expect_failures = [var.zone_name]
}

run "zone_name_empty" {
  command = plan

  variables {
    zone_name = ""
  }

  expect_failures = [var.zone_name]
}

run "api_id_empty" {
  command = plan

  variables {
    api_id = ""
  }

  expect_failures = [var.api_id]
}

run "api_id_blank" {
  command = plan

  variables {
    api_id = "   "
  }

  expect_failures = [var.api_id]
}

run "stage_name_other" {
  command = plan

  variables {
    stage_name = "prod"
  }

  expect_failures = [var.stage_name]
}

run "topic_other_region" {
  command = plan

  variables {
    alarm_topic_arn = "arn:aws:sns:us-east-1::alarms"
  }

  expect_failures = [var.alarm_topic_arn]
}

run "topic_not_sns" {
  command = plan

  variables {
    alarm_topic_arn = "arn:aws:sqs:eu-west-1::alarms"
  }

  expect_failures = [var.alarm_topic_arn]
}

# CloudFront, after the DNS switch: the API Gateway domain is still there, and only the CNAME's target differs.
run "edge_dns" {
  command = plan

  variables {
    custom_domain_enabled = true
    edge_dns_enabled      = true
    edge_target           = "dtest.cloudfront.net"
    edge_validation_option = {
      resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
      resource_record_type  = "CNAME"
      resource_record_value = "_7d1ef0.zz.acm-validations.aws."
    }
  }

  assert {
    condition = jsonencode([
      cloudflare_record.api[0].zone_id, cloudflare_record.api[0].name, cloudflare_record.api[0].type,
      cloudflare_record.api[0].content, cloudflare_record.api[0].proxied, cloudflare_record.api[0].ttl,
    ]) == jsonencode(["zone-id", "api.trainer-dev", "CNAME", "dtest.cloudfront.net", false, 300])
    error_message = "The API CNAME must point at CloudFront, DNS-only."
  }

  assert {
    condition = (
      length(aws_acm_certificate.api) == 1 && length(aws_acm_certificate_validation.api) == 1 &&
      length(aws_cloudwatch_metric_alarm.certificate_expiry) == 1 &&
      length(aws_apigatewayv2_domain_name.api) == 1 && length(aws_apigatewayv2_api_mapping.api) == 1
    )
    error_message = "The API Gateway domain and its certificate must stay until the custom domain is turned off."
  }
}

run "edge_dns_without_custom_domain" {
  command = plan

  variables {
    edge_dns_enabled = true
    edge_target      = "dtest.cloudfront.net"
    edge_validation_option = {
      resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
      resource_record_type  = "CNAME"
      resource_record_value = "_7d1ef0.zz.acm-validations.aws."
    }
  }

  assert {
    condition = (
      length(aws_acm_certificate.api) == 0 && length(aws_acm_certificate_validation.api) == 0 &&
      length(aws_cloudwatch_metric_alarm.certificate_expiry) == 0 &&
      length(aws_apigatewayv2_domain_name.api) == 0 && length(aws_apigatewayv2_api_mapping.api) == 0 &&
      output.certificate_arn == null && output.api_mapping_id == null
    )
    error_message = "The regional certificate, its alarm and the API Gateway domain must go."
  }

  # The same as in dev_certificate_without_domain: the edge certificate renews through this record.
  assert {
    condition = jsonencode([
      cloudflare_record.validation.zone_id, cloudflare_record.validation.name, cloudflare_record.validation.type,
      cloudflare_record.validation.content, cloudflare_record.validation.proxied, cloudflare_record.validation.ttl,
    ]) == jsonencode(["zone-id", "_3f9abc.api.trainer-dev", "CNAME", "_7d1ef0.zz.acm-validations.aws", false, 300])
    error_message = "The validation record must stay as it was."
  }

  assert {
    condition     = cloudflare_record.api[0].content == "dtest.cloudfront.net" && cloudflare_record.api[0].proxied == false
    error_message = "The API CNAME must stay on CloudFront."
  }
}

run "edge_dns_without_its_inputs" {
  command = plan

  variables {
    custom_domain_enabled = true
    edge_dns_enabled      = true
  }

  expect_failures = [var.edge_target, var.edge_validation_option]
}

run "edge_target_elsewhere" {
  command = plan

  variables {
    custom_domain_enabled = true
    edge_dns_enabled      = true
    edge_target           = "dtest.cloudfront.net.evil.test"
    edge_validation_option = {
      resource_record_name  = "_3f9abc.api.trainer-dev.example.com."
      resource_record_type  = "CNAME"
      resource_record_value = "_7d1ef0.zz.acm-validations.aws."
    }
  }

  expect_failures = [var.edge_target]
}

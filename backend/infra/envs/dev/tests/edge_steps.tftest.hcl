# The steps of "Putting CloudFront in front" (../../README.md), applied one after the other to mock providers, and undone.
# As with real providers, what a step creates is unknown until it is applied.
mock_provider "aws" {
  override_resource {
    target = module.service.aws_apigatewayv2_api.main
    values = { id = "api-id", api_endpoint = "https://apitest.execute-api.eu-west-1.amazonaws.com", execution_arn = "arn:aws:execute-api:eu-west-1::api-id" }
  }
  override_resource {
    target = module.service.aws_apigatewayv2_stage.default
    values = { id = "$default" }
  }
  override_resource {
    target = module.service.aws_kms_key.signing
    values = { arn = "arn:aws:kms:eu-west-1::key/signing", key_id = "signing-key-id" }
  }
  override_resource {
    target = module.service.aws_kms_key.mac
    values = { arn = "arn:aws:kms:eu-west-1::key/mac", key_id = "mac-key-id" }
  }
  override_resource {
    target = module.service.aws_sns_topic.alarms
    values = { arn = "arn:aws:sns:eu-west-1::alarms" }
  }
  override_data {
    target = module.service.data.aws_caller_identity.current
    values = { account_id = "ACCOUNT" }
  }
  override_data {
    target = module.service.data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_data {
    target = module.domain.data.aws_region.current
    values = { region = "eu-west-1" }
  }
  override_resource {
    target = module.domain.aws_acm_certificate.api
    values = {
      arn = "arn:aws:acm:eu-west-1::certificate/test"
      domain_validation_options = [{
        domain_name           = "api.trainer-dev.elasticninja.com"
        resource_record_name  = "_3f9abc.api.trainer-dev.elasticninja.com."
        resource_record_type  = "CNAME"
        resource_record_value = "_7d1ef0.zz.acm-validations.aws."
      }]
    }
  }
  override_resource {
    target = module.domain.aws_apigatewayv2_domain_name.api
    values = {
      id                        = "domain-id"
      domain_name_configuration = { target_domain_name = "d-target.execute-api.eu-west-1.amazonaws.com" }
    }
  }
  override_resource {
    target = module.domain.aws_apigatewayv2_api_mapping.api
    values = { id = "mapping-id" }
  }
  override_data {
    target = module.service.data.aws_secretsmanager_secret.db_app
    values = { arn = "arn:aws:secretsmanager:eu-west-1::secret:db-app" }
  }
  override_resource {
    target = module.edge[0].aws_acm_certificate.edge
    values = {
      arn = "arn:aws:acm:us-east-1::certificate/test"
      domain_validation_options = [
        {
          domain_name           = "api.trainer-dev.elasticninja.com"
          resource_record_name  = "_3f9abc.api.trainer-dev.elasticninja.com."
          resource_record_type  = "CNAME"
          resource_record_value = "_7d1ef0.zz.acm-validations.aws."
        },
        {
          domain_name           = "trainer.elasticninja.com"
          resource_record_name  = "_5a5a5a.trainer.elasticninja.com."
          resource_record_type  = "CNAME"
          resource_record_value = "_6b6b6b.zz.acm-validations.aws."
        },
      ]
    }
  }
  override_resource {
    target = module.edge[0].aws_cloudfront_distribution.main
    values = { arn = "arn:aws:cloudfront:::distribution/test", domain_name = "dtest.cloudfront.net" }
  }
  override_resource {
    target = module.edge[0].aws_wafv2_web_acl.edge
    values = { arn = "arn:aws:wafv2:us-east-1::global/webacl/test" }
  }
  mock_resource "aws_cloudfront_function" {
    defaults = { arn = "arn:aws:cloudfront:::function/mock" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam:::role/mock" }
  }
  mock_resource "aws_cloudwatch_event_rule" {
    defaults = { arn = "arn:aws:events:eu-west-1::rule/mock" }
  }
  mock_resource "aws_lambda_function" {
    defaults = { arn = "arn:aws:lambda:eu-west-1::function:mock", invoke_arn = "arn:aws:apigateway:eu-west-1:lambda:path/mock" }
  }
}

mock_provider "cloudflare" {
  override_data {
    target = module.domain.data.cloudflare_zone.main
    values = { id = "zone-id" }
  }
}

mock_provider "random" {
  override_resource {
    target = module.edge[0].random_password.origin["1"]
    values = { result = "made-up-1" }
  }
  override_resource {
    target = module.edge[0].random_password.origin["2"]
    values = { result = "made-up-2" }
  }
}

variables {
  # Built, not written out: the repo must hold nothing that looks like an account id.
  aws_account_id   = format("%012d", 0)
  api_zip_path     = "../../modules/service/tests/fixtures/api.txt"
  sweep_zip_path   = "../../modules/service/tests/fixtures/sweep.txt"
  google_client_id = "fake-client-id.apps.googleusercontent.com"
  alarm_email      = "owner@mail.example"
  db_cluster_arn   = "arn:aws:rds:eu-west-1:${format("%012d", 0)}:cluster:example-cluster"
}

run "edge_step_0_custom_domain_only" {
  command = apply

  variables {
    custom_domain_enabled = true
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "d-target.execute-api.eu-west-1.amazonaws.com"
    error_message = "The API's CNAME must point at API Gateway."
  }

  assert {
    condition     = length(module.edge) == 0
    error_message = "CloudFront must not be there yet."
  }
}

run "edge_step_1_create" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "d-target.execute-api.eu-west-1.amazonaws.com"
    error_message = "The API's CNAME must point at API Gateway."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode([null, null, null])
    error_message = "The API function must have no lock setting."
  }

  assert {
    condition     = output.edge_domain_name == "dtest.cloudfront.net"
    error_message = "CloudFront must be there."
  }
}

run "edge_step_2_dns" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    edge_api_dns_enabled  = true
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode([null, null, null])
    error_message = "The API function must have no lock setting."
  }
}

run "edge_step_3a_log" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_lock_mode      = "log"
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["log", "made-up-1", null])
    error_message = "The function must log with the one secret."
  }
}

run "edge_step_3b_enforce" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_lock_mode      = "enforce"
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-1", null])
    error_message = "The function must enforce with the one secret."
  }
}

run "edge_step_4_old_domain_removed" {
  command = apply

  variables {
    custom_domain_enabled = false
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_lock_mode      = "enforce"
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = module.domain.api_mapping_id == null && module.domain.certificate_arn == null
    error_message = "The API Gateway domain and its certificate must go."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-1", null])
    error_message = "The lock must stay as it was."
  }
}

# The API must accept what CloudFront sends before and after each of the three.
run "edge_rotation_1_accept_the_new" {
  command = apply

  variables {
    custom_domain_enabled       = false
    edge_enabled                = true
    edge_api_dns_enabled        = true
    origin_lock_mode            = "enforce"
    origin_secret_also_accepted = 2
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-1", "made-up-2"])
    error_message = "The function must get both secrets, the one CloudFront sends first."
  }

}

run "edge_rotation_2_send_the_new" {
  command = apply

  variables {
    custom_domain_enabled       = false
    edge_enabled                = true
    edge_api_dns_enabled        = true
    origin_lock_mode            = "enforce"
    origin_secret_version       = 2
    origin_secret_also_accepted = 1
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-2", "made-up-1"])
    error_message = "The function must get both secrets, the one CloudFront sends first."
  }
}

run "edge_rotation_3_drop_the_old" {
  command = apply

  variables {
    custom_domain_enabled = false
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_lock_mode      = "enforce"
    origin_secret_version = 2
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-2", null])
    error_message = "The function must get the new secret only."
  }
}

run "edge_undo_step_4" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_lock_mode      = "enforce"
    origin_secret_version = 2
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode(["enforce", "made-up-2", null])
    error_message = "The lock must stay as it was."
  }
}

run "edge_undo_step_3" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    edge_api_dns_enabled  = true
    origin_secret_version = 2
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "dtest.cloudfront.net"
    error_message = "The API's CNAME must point at CloudFront."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode([null, null, null])
    error_message = "The API function must have no lock setting."
  }
}

run "edge_undo_step_2" {
  command = apply

  variables {
    custom_domain_enabled = true
    edge_enabled          = true
    origin_secret_version = 2
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "d-target.execute-api.eu-west-1.amazonaws.com"
    error_message = "The API's CNAME must point at API Gateway."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode([null, null, null])
    error_message = "The API function must have no lock setting."
  }

  assert {
    condition     = output.edge_domain_name == "dtest.cloudfront.net"
    error_message = "CloudFront must stay."
  }
}

run "edge_undo_step_1" {
  command = apply

  variables {
    custom_domain_enabled = true
    origin_secret_version = 2
  }

  assert {
    condition     = module.domain.api_mapping_id == "mapping-id" && module.domain.certificate_arn != null
    error_message = "The API Gateway domain and its certificate must be there."
  }

  assert {
    condition     = module.domain.cname_target == "d-target.execute-api.eu-west-1.amazonaws.com"
    error_message = "The API's CNAME must point at API Gateway."
  }

  assert {
    condition     = nonsensitive(jsonencode(module.service.origin_lock)) == jsonencode([null, null, null])
    error_message = "The API function must have no lock setting."
  }

  assert {
    condition     = length(module.edge) == 0 && output.edge_domain_name == null
    error_message = "CloudFront must go."
  }
}

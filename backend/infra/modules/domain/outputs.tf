output "hostname" {
  value = var.hostname
}

output "url" {
  value = "https://${var.hostname}"
}

# Null once the regional certificate is gone.
output "certificate_arn" {
  value = one(aws_acm_certificate.api[*].arn)
}

# Where the hostname points. Null without a CNAME.
output "cname_target" {
  value = one(cloudflare_record.api[*].content)
}

# For modules/edge.
output "zone_id" {
  value = data.cloudflare_zone.main.id
}

output "validation_fqdn" {
  value = cloudflare_record.validation.hostname
}

# Null until the custom domain is enabled. Check it before turning off the API's default address.
output "api_mapping_id" {
  value = one(aws_apigatewayv2_api_mapping.api[*].id)
}

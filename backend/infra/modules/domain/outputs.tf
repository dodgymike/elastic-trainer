output "hostname" {
  value = var.hostname
}

output "url" {
  value = "https://${var.hostname}"
}

output "certificate_arn" {
  value = aws_acm_certificate.api.arn
}

# Null until the custom domain is enabled. Check it before turning off the API's default address.
output "api_mapping_id" {
  value = one(aws_apigatewayv2_api_mapping.api[*].id)
}

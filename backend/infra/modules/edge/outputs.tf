output "distribution_domain_name" {
  value = aws_cloudfront_distribution.main.domain_name
}

# The API hostname's proof, for modules/domain to keep once the regional certificate is gone.
output "api_validation_option" {
  value = one([for o in aws_acm_certificate.edge.domain_validation_options : o if o.domain_name == var.api_hostname])
}

# For modules/service only: the one CloudFront sends, then the other accepted one, if any. Never output it from an
# envs/ root.
output "origin_secrets" {
  value     = [for v in local.secret_versions : random_password.origin[v].result]
  sensitive = true
}

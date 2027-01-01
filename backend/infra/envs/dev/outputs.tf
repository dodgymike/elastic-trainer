output "api_id" {
  value = module.service.api_id
}

output "stage_id" {
  value = module.service.stage_id
}

output "api_endpoint" {
  value = module.service.api_endpoint
}

output "db_name" {
  value = module.service.db_name
}

output "api_function_name" {
  value = module.service.api_function_name
}

output "sweep_function_name" {
  value = module.service.sweep_function_name
}

output "signing_key_id" {
  value = module.service.signing_key_id
}

output "mac_key_id" {
  value = module.service.mac_key_id
}

# For testing CloudFront before the DNS switch. Null while it is off.
output "edge_domain_name" {
  value = var.edge_enabled ? module.edge[0].distribution_domain_name : null
}

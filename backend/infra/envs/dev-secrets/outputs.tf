output "owner_secret_name" {
  value = module.db_secrets.owner_secret_name
}

output "app_secret_name" {
  value = module.db_secrets.app_secret_name
}

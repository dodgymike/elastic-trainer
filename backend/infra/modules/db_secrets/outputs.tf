# Not indexed by key: `terraform import` after a lost state evaluates these before both secrets are in the state.
output "owner_secret_name" {
  value = one([for k, s in aws_secretsmanager_secret.db : s.name if k == "owner"])
}

output "app_secret_name" {
  value = one([for k, s in aws_secretsmanager_secret.db : s.name if k == "app"])
}

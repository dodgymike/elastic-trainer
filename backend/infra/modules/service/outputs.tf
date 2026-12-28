output "api_id" {
  value = aws_apigatewayv2_api.main.id
}

output "stage_id" {
  value = aws_apigatewayv2_stage.default.id
}

output "api_endpoint" {
  value = aws_apigatewayv2_api.main.api_endpoint
}

output "db_name" {
  value = local.db_name
}

output "api_function_name" {
  value = aws_lambda_function.api.function_name
}

output "sweep_function_name" {
  value = aws_lambda_function.sweep.function_name
}

output "signing_key_id" {
  value = aws_kms_key.signing.key_id
}

output "mac_key_id" {
  value = aws_kms_key.mac.key_id
}

# For the tests of envs/dev: what the API function is told about the origin lock, the secret CloudFront sends first.
output "origin_lock" {
  value = [
    for name in ["ORIGIN_LOCK_MODE", "ORIGIN_SECRET", "ORIGIN_SECRET_ALSO_ACCEPTED"] :
    lookup(aws_lambda_function.api.environment[0].variables, name, null)
  ]
  sensitive = true
}

# For modules/domain. Never output it from an envs/ root: it holds the account id.
output "alarm_topic_arn" {
  value = aws_sns_topic.alarms.arn
}

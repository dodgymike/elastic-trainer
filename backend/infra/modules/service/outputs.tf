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

# For modules/domain. Never output it from an envs/ root: it holds the account id.
output "alarm_topic_arn" {
  value = aws_sns_topic.alarms.arn
}

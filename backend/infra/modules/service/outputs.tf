output "api_id" {
  value = aws_apigatewayv2_api.main.id
}

output "stage_id" {
  value = aws_apigatewayv2_stage.default.id
}

output "api_endpoint" {
  value = aws_apigatewayv2_api.main.api_endpoint
}

output "table_name" {
  value = aws_dynamodb_table.main.name
}

output "active_table_name" {
  value = local.active_table_name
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

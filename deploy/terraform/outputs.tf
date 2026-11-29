output "vault_kms_key_alias" { value = aws_kms_alias.vault_kek.name }
output "token_vault_role_arn" { value = aws_iam_role.task["token-vault"].arn }
output "clearing_recon_role_arn" { value = aws_iam_role.task["clearing-recon"].arn }
output "clearing_bucket" { value = aws_s3_bucket.clearing.id }
output "crl_bucket" { value = aws_s3_bucket.crl.id }
output "services_ca_arn" { value = module.services_ca.arn }
output "terminals_ca_arn" { value = module.terminals_ca.arn }
output "secret_arns" { value = { for k, s in aws_secretsmanager_secret.this : k => s.arn } }

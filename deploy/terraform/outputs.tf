output "vault_kms_key_alias" { value = aws_kms_alias.vault_kek.name }
output "token_vault_role_arn" { value = aws_iam_role.task["token-vault"].arn }
output "clearing_recon_role_arn" { value = aws_iam_role.task["clearing-recon"].arn }
output "clearing_bucket" { value = aws_s3_bucket.clearing.id }
output "crl_bucket" { value = aws_s3_bucket.crl.id }
output "services_ca_arn" { value = module.services_ca.arn }
output "terminals_ca_arn" { value = module.terminals_ca.arn }
output "secret_arns" { value = { for k, s in aws_secretsmanager_secret.this : k => s.arn } }

# M6b
output "namespace" { value = local.namespace }
output "tls_secret_arns" { value = { for s, x in aws_secretsmanager_secret.tls : s => x.arn } }
output "ecs_cluster" { value = aws_ecs_cluster.this.name }
output "db_instances" { value = { for d, i in aws_db_instance.this : d => i.identifier } }
output "db_master_secrets" { value = { for d, i in aws_db_instance.this : d => i.master_user_secret[0].secret_arn } }
output "kafka_bootstrap_tls" { value = aws_msk_cluster.this.bootstrap_brokers_tls }
output "public_security_groups" { value = [aws_security_group.this["alb"].id, aws_security_group.this["nlb"].id] }
output "vpc_id" { value = aws_vpc.this.id }
output "execution_role_arns" { value = { for s, r in aws_iam_role.execution : s => r.arn } }

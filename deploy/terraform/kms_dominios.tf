# CMK por dominio (arquitectura §4): datos (bases, Kafka, cache, imagenes, secretos), CDE (la base del vault) y logs.
# Los servicios administrados usan la clave en nombre de quien llama (kms:ViaService); los logs, con su principal.
locals {
  kms_admin = {
    Sid       = "Administracion"
    Effect    = "Allow"
    Principal = { AWS = "arn:aws:iam::${var.account_id}:root" }
    Action = ["kms:Create*", "kms:Describe*", "kms:Enable*", "kms:List*", "kms:Put*", "kms:Update*", "kms:Revoke*",
      "kms:Disable*", "kms:Get*", "kms:Delete*", "kms:TagResource", "kms:UntagResource", "kms:ScheduleKeyDeletion",
    "kms:CancelKeyDeletion", "kms:RotateKeyOnDemand"]
    Resource = "*"
  }
  kms_via = {
    data = ["rds", "kafka", "elasticache", "ecr", "elasticfilesystem"]
    cde  = ["rds"]
  }
}

resource "aws_kms_key" "domain" {
  for_each                = local.kms_via
  description             = "${var.name}: ${each.key}"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [local.kms_admin, {
      Sid       = "ServiciosAdministrados"
      Effect    = "Allow"
      Principal = { AWS = "*" }
      Action    = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:CreateGrant", "kms:DescribeKey"]
      Resource  = "*"
      Condition = {
        StringEquals = {
          "kms:CallerAccount" = var.account_id
          "kms:ViaService"    = [for s in each.value : "${s}.${var.region}.amazonaws.com"]
        }
      }
    }]
  })
}

resource "aws_kms_alias" "domain" {
  for_each      = local.kms_via
  name          = "alias/${var.name}/${each.key}"
  target_key_id = aws_kms_key.domain[each.key].key_id
}

resource "aws_kms_key" "logs" {
  description             = "${var.name}: logs"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [local.kms_admin, {
      Sid       = "CloudWatchLogs"
      Effect    = "Allow"
      Principal = { Service = "logs.${var.region}.amazonaws.com" }
      Action    = ["kms:Encrypt*", "kms:Decrypt*", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:Describe*"]
      Resource  = "*"
      Condition = {
        ArnLike = { "kms:EncryptionContext:aws:logs:arn" = "arn:aws:logs:${var.region}:${var.account_id}:*" }
      }
    }]
  })
}

resource "aws_kms_alias" "logs" {
  name          = "alias/${var.name}/logs"
  target_key_id = aws_kms_key.logs.key_id
}

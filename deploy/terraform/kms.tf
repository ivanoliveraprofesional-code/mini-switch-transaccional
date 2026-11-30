# KEK del vault (ADR 0009, ADR 0035): CMK simetrica con rotacion anual. Envuelve las DEK por registro con el contexto
# purpose=token-vault-dek; la politica solo deja usarla a la tarea del vault y con ese contexto. El emulador no evalua
# politicas (arquitectura §5): se declaran igual, no se presentan como control.
resource "aws_kms_key" "vault_kek" {
  description             = "${var.name}: KEK de token-vault"
  key_usage               = "ENCRYPT_DECRYPT"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "Administracion"
        Effect    = "Allow"
        Principal = { AWS = "arn:aws:iam::${var.account_id}:root" }
        Action = ["kms:Create*", "kms:Describe*", "kms:Enable*", "kms:List*", "kms:Put*", "kms:Update*",
          "kms:Revoke*", "kms:Disable*", "kms:Get*", "kms:Delete*", "kms:TagResource", "kms:UntagResource",
        "kms:ScheduleKeyDeletion", "kms:CancelKeyDeletion", "kms:RotateKeyOnDemand"]
        Resource = "*"
      },
      {
        Sid       = "SoloElVaultYSoloParaSusDek"
        Effect    = "Allow"
        Principal = { AWS = aws_iam_role.task["token-vault"].arn }
        Action    = ["kms:Encrypt", "kms:Decrypt"]
        Resource  = "*"
        Condition = { StringEquals = { "kms:EncryptionContext:purpose" = "token-vault-dek" } }
      },
      {
        Sid       = "WarmUp"
        Effect    = "Allow"
        Principal = { AWS = aws_iam_role.task["token-vault"].arn }
        Action    = ["kms:DescribeKey"]
        Resource  = "*"
      }
    ]
  })
}

# Cifrado del archivo de clearing en S3 (SSE-KMS con bucket key): la usa S3 en nombre de clearing-recon y de nadie mas.
resource "aws_kms_key" "clearing" {
  description             = "${var.name}: archivo de clearing (SSE-KMS)"
  key_usage               = "ENCRYPT_DECRYPT"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "Administracion"
        Effect    = "Allow"
        Principal = { AWS = "arn:aws:iam::${var.account_id}:root" }
        Action = ["kms:Create*", "kms:Describe*", "kms:Enable*", "kms:List*", "kms:Put*", "kms:Update*",
          "kms:Revoke*", "kms:Disable*", "kms:Get*", "kms:Delete*", "kms:TagResource", "kms:UntagResource",
        "kms:ScheduleKeyDeletion", "kms:CancelKeyDeletion", "kms:RotateKeyOnDemand"]
        Resource = "*"
      },
      {
        Sid       = "SoloS3EnNombreDeLaConciliacion"
        Effect    = "Allow"
        Principal = { AWS = aws_iam_role.task["clearing-recon"].arn }
        Action    = ["kms:GenerateDataKey", "kms:Decrypt"]
        Resource  = "*"
        Condition = { StringEquals = { "kms:ViaService" = "s3.${var.region}.amazonaws.com" } }
      }
    ]
  })
}

resource "aws_kms_alias" "clearing" {
  name          = "alias/${var.name}/clearing"
  target_key_id = aws_kms_key.clearing.key_id
}

resource "aws_kms_alias" "vault_kek" {
  name          = "alias/${var.name}/token-vault-kek"
  target_key_id = aws_kms_key.vault_kek.key_id
}

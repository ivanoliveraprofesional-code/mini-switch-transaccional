# Archivo de clearing (M5, ADR 0035): Object Lock COMPLIANCE por defecto. clearing-recon verifica al arrancar que el
# bucket tenga versionado y COMPLIANCE, y si no, no arranca. Sin ACL ni acceso publico.
resource "aws_s3_bucket" "clearing" {
  bucket              = "${var.name}-clearing"
  object_lock_enabled = true
  # COMPLIANCE: aunque se pidiera, S3 no borra versiones retenidas. En el emulador scripts/aws.sh descarta todo.
  force_destroy = var.emulator
}

resource "aws_s3_bucket_versioning" "clearing" {
  bucket = aws_s3_bucket.clearing.id
  versioning_configuration { status = "Enabled" }
}

resource "aws_s3_bucket_object_lock_configuration" "clearing" {
  bucket = aws_s3_bucket.clearing.id
  rule {
    default_retention {
      mode = "COMPLIANCE"
      days = var.clearing_retention_days
    }
  }
  depends_on = [aws_s3_bucket_versioning.clearing]
}

# CRL de las dos CA privadas: ACM Private CA lo escribe; los servidores que verifican clientes lo bajan
# (tools/aws-ops) y lo recargan sin reiniciar (ADR 0018). Tampoco publico: lo lee quien tiene permiso.
resource "aws_s3_bucket" "crl" {
  bucket        = "${var.name}-pki-crl"
  force_destroy = true # el CRL se regenera; no es evidencia
}

locals {
  buckets = { clearing = aws_s3_bucket.clearing.id, crl = aws_s3_bucket.crl.id }
}

resource "aws_s3_bucket_public_access_block" "all" {
  for_each                = local.buckets
  bucket                  = each.value
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# Sin ACL: el duenio del bucket es duenio de todo (por eso la CA escribe el CRL con BUCKET_OWNER_FULL_CONTROL).
resource "aws_s3_bucket_ownership_controls" "all" {
  for_each = local.buckets
  bucket   = each.value
  rule { object_ownership = "BucketOwnerEnforced" }
}

# El archivo de clearing con SSE-KMS (su CMK, ver kms.tf). El CRL con SSE-S3: es informacion publica por diseno
# (cualquiera que verifique un certificado tiene que poder leerlo) y una CMK solo agregaria un permiso mas a la CA.
resource "aws_s3_bucket_server_side_encryption_configuration" "clearing" {
  bucket = aws_s3_bucket.clearing.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.clearing.arn
    }
    bucket_key_enabled = true
  }
}

#trivy:ignore:AVD-AWS-0132 el CRL es publico por diseno; SSE-S3 alcanza (ver arriba)
resource "aws_s3_bucket_server_side_encryption_configuration" "crl" {
  bucket = aws_s3_bucket.crl.id
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
}

resource "aws_s3_bucket_policy" "crl" {
  bucket = aws_s3_bucket.crl.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "AcmPrivateCaEscribeElCrl"
      Effect    = "Allow"
      Principal = { Service = "acm-pca.amazonaws.com" }
      Action    = ["s3:PutObject", "s3:GetBucketAcl", "s3:GetBucketLocation"]
      Resource  = [aws_s3_bucket.crl.arn, "${aws_s3_bucket.crl.arn}/*"]
      Condition = { StringEquals = { "aws:SourceAccount" = var.account_id } }
    }]
  })
  depends_on = [aws_s3_bucket_public_access_block.all]
}

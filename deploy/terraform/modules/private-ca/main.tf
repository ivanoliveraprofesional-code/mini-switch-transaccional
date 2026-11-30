# CA raiz de ACM Private CA, EC P-256 (como scripts/dev-pki.sh), instalada con su propio certificado y con CRL en S3.
terraform {
  required_providers {
    aws = { source = "hashicorp/aws" }
  }
}

variable "common_name" { type = string }
variable "crl_bucket" { type = string }
# Raiz de 10 anios: ACM emite hojas de 13 meses y la CA tiene que durar mas que ellas (con 1 anio, ACM falla con
# PCA_INVALID_DURATION, en el emulador y en AWS). Las hojas mTLS de los servicios siguen siendo de 30/90 dias.
variable "validity_years" {
  type    = number
  default = 10
}

resource "aws_acmpca_certificate_authority" "this" {
  type       = "ROOT"
  usage_mode = "GENERAL_PURPOSE"
  certificate_authority_configuration {
    key_algorithm     = "EC_prime256v1" # gitleaks:allow (nombre del algoritmo, no una clave)
    signing_algorithm = "SHA256WITHECDSA"
    subject { common_name = var.common_name }
  }
  revocation_configuration {
    crl_configuration {
      enabled            = true
      expiration_in_days = 7
      s3_bucket_name     = var.crl_bucket
      # el bucket no admite ACL (BucketOwnerEnforced): con el default (PUBLIC_READ) el CRL no se escribe
      s3_object_acl = "BUCKET_OWNER_FULL_CONTROL"
    }
  }
  permanent_deletion_time_in_days = 7
}

resource "aws_acmpca_certificate" "root" {
  certificate_authority_arn   = aws_acmpca_certificate_authority.this.arn
  certificate_signing_request = aws_acmpca_certificate_authority.this.certificate_signing_request
  signing_algorithm           = "SHA256WITHECDSA"
  template_arn                = "arn:aws:acm-pca:::template/RootCACertificate/V1"
  validity {
    type  = "YEARS"
    value = var.validity_years
  }
}

resource "aws_acmpca_certificate_authority_certificate" "this" {
  certificate_authority_arn = aws_acmpca_certificate_authority.this.arn
  certificate               = aws_acmpca_certificate.root.certificate
  certificate_chain         = aws_acmpca_certificate.root.certificate_chain
}

# ACM emite y renueva certificados de esta CA (el del ALB de la wallet).
resource "aws_acmpca_permission" "acm" {
  certificate_authority_arn = aws_acmpca_certificate_authority.this.arn
  principal                 = "acm.amazonaws.com"
  actions                   = ["IssueCertificate", "GetCertificate", "ListPermissions"]
}

output "arn" {
  value      = aws_acmpca_certificate_authority.this.arn
  depends_on = [aws_acmpca_certificate_authority_certificate.this]
}

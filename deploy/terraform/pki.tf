# Dos CA privadas separadas, como la PKI local (ADR 0018): servicios y terminales. Una identidad solo vale si la
# firmo la CA de su tipo. Las hojas las emite tools/aws-ops (scripts/aws-pki.sh): la clave nunca sale de donde se usa.
module "services_ca" {
  source      = "./modules/private-ca"
  common_name = "${var.name} services CA"
  crl_bucket  = aws_s3_bucket.crl.id
  depends_on  = [aws_s3_bucket_policy.crl, aws_s3_bucket_ownership_controls.all]
}

module "terminals_ca" {
  source      = "./modules/private-ca"
  common_name = "${var.name} terminals CA"
  crl_bucket  = aws_s3_bucket.crl.id
  depends_on  = [aws_s3_bucket_policy.crl, aws_s3_bucket_ownership_controls.all]
}

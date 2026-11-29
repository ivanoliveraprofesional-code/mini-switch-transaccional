# Contra aws-emulator el endpoint, las credenciales y la CA llegan por el entorno (AWS_ENDPOINT_URL,
# AWS_SHARED_CREDENTIALS_FILE, AWS_CA_BUNDLE; ver scripts/aws.sh).
#
# S3 Control no llega al emulador (el SDK antepone la cuenta al host: 000000000000.127.0.0.1) y el provider lee los
# tags de un bucket por S3 Control. Sin la cuenta (skip_credentials_validation + skip_requesting_account_id) vuelve a
# GetBucketTagging. Solo en el emulador: en AWS la cuenta hace falta (ARN, politicas).
provider "aws" {
  region                      = var.region
  s3_use_path_style           = var.emulator
  skip_credentials_validation = var.emulator
  skip_requesting_account_id  = var.emulator
  skip_metadata_api_check     = true

  default_tags {
    tags = { project = "mini-switch", milestone = "M6", managed_by = "terraform" }
  }
}

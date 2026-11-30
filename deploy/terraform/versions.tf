# M6 (ADR 0035): lo que usan los adaptadores AWS del switch, contra aws-emulator (scripts/aws.sh). Versiones fijadas.
terraform {
  # >= 1.11: argumentos write-only (secret_string_wo) y recursos efimeros: los secretos no quedan en el estado
  required_version = ">= 1.11"
  required_providers {
    aws    = { source = "hashicorp/aws", version = "6.73.0" }
    random = { source = "hashicorp/random", version = "3.9.1" }
  }
}

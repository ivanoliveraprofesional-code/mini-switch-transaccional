# Secretos de los servicios en Secrets Manager. El valor sale de un recurso efimero y se escribe con un argumento
# write-only: no queda ni en el plan ni en el estado. Rotar = subir local.secret_version.
locals {
  secrets = {
    "qr-service/token-key"       = { length = 44, special = true, override = "+/" } # HMAC del QR (>= 256 bits)
    "token-vault/index-key"      = { length = 44, special = true, override = "+/" } # HMAC del indice de PAN
    "keycloak/db-password"       = { length = 32, special = false, override = "" }
    "valkey/qr-service-password" = { length = 32, special = false, override = "" }
    # Usuarios de aplicacion de las bases (M6b): los crean las migraciones de cada owner (mismo nombre que el Compose)
    "db/issuer_app" = { length = 32, special = false, override = "" }
    "db/recon_ro"   = { length = 32, special = false, override = "" }
    "db/recon_app"  = { length = 32, special = false, override = "" }
    "db/qr_app"     = { length = 32, special = false, override = "" }
    "db/router_app" = { length = 32, special = false, override = "" }
  }
  secret_version = 1
}

ephemeral "random_password" "secret" {
  for_each         = local.secrets
  length           = each.value.length
  special          = each.value.special
  override_special = each.value.override
}

# Certificado mTLS de cada tarea (M6b, ADR 0036): JSON {cert, key, ca, terminalCa} que sube scripts/aws-pki.sh (la
# clave se genera fuera de Terraform y nunca pasa por el estado). Solo el rol de ejecucion de esa tarea lo lee; lo
# entrega a pki-sync, que lo deja en archivos para switch-tls.
resource "aws_secretsmanager_secret" "tls" {
  for_each = local.services
  name     = "${var.name}/tls/${each.key}"
  # Clave administrada de Secrets Manager, como el resto de los secretos: con la CMK de datos, aws-emulator 1.0.826
  # niega el uso de KMS a Secrets Manager (no le pasa kms:ViaService a la politica de la clave).
  recovery_window_in_days = var.emulator ? 0 : 30
}

resource "aws_secretsmanager_secret" "this" {
  for_each                = local.secrets
  name                    = "${var.name}/${each.key}"
  recovery_window_in_days = var.emulator ? 0 : 30
}

resource "aws_secretsmanager_secret_version" "this" {
  for_each                 = local.secrets
  secret_id                = aws_secretsmanager_secret.this[each.key].id
  secret_string_wo         = ephemeral.random_password.secret[each.key].result
  secret_string_wo_version = local.secret_version
}

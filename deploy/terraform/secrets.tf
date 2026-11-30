# Secretos de los servicios en Secrets Manager. El valor sale de un recurso efimero y se escribe con un argumento
# write-only: no queda ni en el plan ni en el estado. Rotar = subir local.secret_version.
locals {
  secrets = {
    "qr-service/token-key"       = { length = 44, special = true, override = "+/" } # HMAC del QR (>= 256 bits)
    "token-vault/index-key"      = { length = 44, special = true, override = "+/" } # HMAC del indice de PAN
    "keycloak/db-password"       = { length = 32, special = false, override = "" }
    "valkey/qr-service-password" = { length = 32, special = false, override = "" }
  }
  secret_version = 1
}

ephemeral "random_password" "secret" {
  for_each         = local.secrets
  length           = each.value.length
  special          = each.value.special
  override_special = each.value.override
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

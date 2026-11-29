#!/usr/bin/env bash
# Genera deploy/compose/.env con secretos ALEATORIOS para el entorno local. El archivo esta en .gitignore: nunca se
# commitea. Si ya existe, solo AGREGA las variables que falten (p. ej. las de un servicio nuevo); nunca cambia las
# existentes (regenerarlas obligaria a recrear las bases y el vault).
set -euo pipefail
cd "$(dirname "$0")/.."
env_file=deploy/compose/.env
rand_b64() { head -c 32 /dev/urandom | base64 | tr -d '\n'; }
rand_pw() { head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }

declare -A wanted=(
  [ISSUER_DB_OWNER]=issuer_owner
  [ISSUER_DB_OWNER_PASSWORD]="$(rand_pw)"
  [ISSUER_DB_APP_PASSWORD]="$(rand_pw)"
  [RECON_DB_PASSWORD]="$(rand_pw)"
  [VAULT_DB_OWNER]=vault_owner
  [VAULT_DB_OWNER_PASSWORD]="$(rand_pw)"
  [VAULT_KEK]="$(rand_b64)"
  [VAULT_INDEX_KEY]="$(rand_b64)"
  [QR_DB_OWNER]=qr_owner
  [QR_DB_OWNER_PASSWORD]="$(rand_pw)"
  [QR_DB_APP_PASSWORD]="$(rand_pw)"
  [QR_TOKEN_KEY]="$(rand_b64)"
  [RECON_DB_OWNER]=recon_owner
  [RECON_DB_OWNER_PASSWORD]="$(rand_pw)"
  [RECON_DB_APP_PASSWORD]="$(rand_pw)"
  [ROUTER_DB_OWNER]=router_owner
  [ROUTER_DB_OWNER_PASSWORD]="$(rand_pw)"
  [ROUTER_DB_APP_PASSWORD]="$(rand_pw)"
  [GRAFANA_ADMIN_PASSWORD]="$(rand_pw)"
  # Wallet (ADR 0019, ADR 0034): Valkey de qr-service y el usuario de prueba del realm (tools/wallet-client).
  [VALKEY_QR_PASSWORD]="$(rand_pw)"
  [WALLET_DEMO_PASSWORD]="$(rand_pw)"
  # Base de Keycloak (M6): postgres-keycloak
  [KEYCLOAK_DB_PASSWORD]="$(rand_pw)"
  # Kafka SCRAM (ADR 0018 etapa 3): una contrasena por servicio, ademas de su certificado.
  [KAFKA_SCRAM_ACQUIRER_GATEWAY]="$(rand_pw)"
  [KAFKA_SCRAM_SWITCH_ROUTER]="$(rand_pw)"
  [KAFKA_SCRAM_ISSUER_AUTHORIZER]="$(rand_pw)"
  [KAFKA_SCRAM_CLEARING_RECON]="$(rand_pw)"
  [KAFKA_SCRAM_QR_SERVICE]="$(rand_pw)"
  [KAFKA_SCRAM_KAFKA_ADMIN]="$(rand_pw)"
)

# Herramientas del pipeline (deploy/pipeline/.env): SonarQube y Faraday.
declare -A pipeline=(
  [SONAR_DB_PASSWORD]="$(rand_pw)"
  [SONAR_ADMIN_PASSWORD]="$(rand_pw)Aa1!"
  [FARADAY_DB_PASSWORD]="$(rand_pw)"
  [FARADAY_PASSWORD]="$(rand_pw)"
)

umask 077
# write_env <archivo> <nombre del array asociativo>: agrega solo las variables que falten.
write_env() {
  local file=$1
  local -n vars=$2
  if [[ ! -f "$file" ]]; then
    echo "# Generado por scripts/dev-secrets.sh — SOLO DESARROLLO LOCAL. No commitear, no reutilizar." > "$file"
  fi
  local added=0
  for key in $(printf '%s\n' "${!vars[@]}" | sort); do
    if ! grep -q "^${key}=" "$file"; then
      echo "${key}=${vars[$key]}" >> "$file"
      added=$((added + 1))
    fi
  done
  echo "$file: $added variables nuevas (las existentes no se tocan)."
}
write_env "$env_file" wanted
write_env deploy/pipeline/.env pipeline
echo "Usuarios: Grafana admin; SonarQube admin; Faraday faraday."

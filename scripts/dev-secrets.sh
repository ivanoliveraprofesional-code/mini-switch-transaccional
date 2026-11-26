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
)

umask 077
if [[ ! -f "$env_file" ]]; then
  echo "# Generado por scripts/dev-secrets.sh — SOLO DESARROLLO LOCAL. No commitear, no reutilizar." > "$env_file"
fi
added=0
for key in $(printf '%s\n' "${!wanted[@]}" | sort); do
  if ! grep -q "^${key}=" "$env_file"; then
    echo "${key}=${wanted[$key]}" >> "$env_file"
    added=$((added + 1))
  fi
done
echo "$env_file: $added variables nuevas (las existentes no se tocan). Usuario de Grafana: admin."

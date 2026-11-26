#!/usr/bin/env bash
# Genera deploy/compose/.env con secretos ALEATORIOS para el entorno local. El archivo esta en .gitignore: nunca se
# commitea. Si ya existe, no se toca (borrarlo para regenerar: implica recrear las bases y el vault).
set -euo pipefail
cd "$(dirname "$0")/.."
env_file=deploy/compose/.env
if [[ -f "$env_file" ]]; then
  echo "ya existe $env_file (no se modifica)"
  exit 0
fi
rand_b64() { head -c 32 /dev/urandom | base64 | tr -d '\n'; }
rand_pw() { head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }
umask 077
cat > "$env_file" <<EOF
# Generado por scripts/dev-secrets.sh — SOLO DESARROLLO LOCAL. No commitear, no reutilizar en otros entornos.
ISSUER_DB_OWNER=issuer_owner
ISSUER_DB_OWNER_PASSWORD=$(rand_pw)
ISSUER_DB_APP_PASSWORD=$(rand_pw)
RECON_DB_PASSWORD=$(rand_pw)
VAULT_DB_OWNER=vault_owner
VAULT_DB_OWNER_PASSWORD=$(rand_pw)
VAULT_KEK=$(rand_b64)
VAULT_INDEX_KEY=$(rand_b64)
GRAFANA_ADMIN_PASSWORD=$(rand_pw)
EOF
echo "creado $env_file (permisos 600). Usuario de Grafana: admin; contrasenia en GRAFANA_ADMIN_PASSWORD."

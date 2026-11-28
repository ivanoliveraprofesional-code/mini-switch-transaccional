#!/usr/bin/env bash
# Revoca el certificado de una terminal (o de un servicio con --service) — ADR 0018 etapa 3 y ADR 0030.
# Es la accion HUMANA e irreversible frente a un compromiso confirmado (la cuarentena automatica ya corto el dinero):
#
#   scripts/revoke-terminal.sh ATM00002            # terminal
#   scripts/revoke-terminal.sh --service qr-service # servicio (todos sus certificados, tambien los de base)
#
# Necesita la clave de la CA (deploy/compose/pki/ca), que ningun contenedor monta. Re-firma el CRL; gateway, qr-service,
# conciliacion y los demas servidores TLS lo recargan solos (cada 30 s) y cortan las conexiones abiertas del
# certificado. Postgres relee el CRL con un reload (se hace aca). Volver a operar exige un certificado NUEVO: borrar el
# directorio de la identidad y correr scripts/dev-pki.sh (otro serial = otra terminal para el CRL).
set -euo pipefail
export MSYS_NO_PATHCONV=1
cd "$(dirname "$0")/.."
out=deploy/compose/pki
kind=terminal
if [[ "${1:-}" == "--service" ]]; then kind=service; shift; fi
id=${1:?uso: revoke-terminal.sh [--service] <id>}
[[ "$id" =~ ^[A-Za-z0-9][A-Za-z0-9-]{0,62}$ ]] || { echo "identidad invalida" >&2; exit 2; }
ca=$([[ $kind == terminal ]] && echo terminals-ca || echo services-ca)
[[ -f "$out/$id/cert.pem" ]] || { echo "no existe $out/$id/cert.pem" >&2; exit 2; }

bash scripts/dev-pki.sh --crl-only >/dev/null   # crea la base de revocaciones si falta
mapfile -t certs < <(find "$out/$id" -name cert.pem)
for c in "${certs[@]}"; do
  openssl ca -config "$out/ca/$ca.cnf" -keyfile "$out/ca/$ca.key" -cert "$out/ca/$ca.crt" -revoke "$c" \
    -crl_reason keyCompromise 2>/dev/null || true   # ya revocado: no es error
  echo "revocado: $(openssl x509 -in "$c" -noout -subject -serial | tr '\n' ' ')"
done
bash scripts/dev-pki.sh --crl-only
echo "CRL publicado en $out/crl/crl.pem: los servicios lo aplican en <= 30 s sin reiniciar."
if command -v docker >/dev/null && docker compose -f deploy/compose/compose.yaml ps -q >/dev/null 2>&1; then
  for db in postgres-issuer postgres-vault postgres-qr postgres-recon postgres-router; do
    docker compose -f deploy/compose/compose.yaml kill -s SIGHUP "$db" >/dev/null 2>&1 || true
  done
  echo "Postgres recargo el CRL."
fi

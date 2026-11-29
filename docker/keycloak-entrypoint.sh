#!/bin/bash
# Keycloak con Postgres por TLS y certificado de cliente (M6, ADR 0035). pgjdbc exige que la clave del cliente
# (PKCS#8 DER) sea 0600 del usuario que corre (o 0640 de root): un montaje de solo lectura (o un bind mount de Windows)
# no lo garantiza, asi que se copia a /tmp (tmpfs) antes de arrancar, como hace deploy/compose/postgres/tls-entrypoint.sh.
set -euo pipefail
src=${KC_DB_CLIENT_KEY_SOURCE:-/run/secrets/tls/db/key.pk8}
if [[ -f "$src" ]]; then
  umask 077
  mkdir -p /tmp/kc-db
  cp "$src" /tmp/kc-db/key.pk8
  chmod 0600 /tmp/kc-db/key.pk8
fi
exec /opt/keycloak/bin/kc.sh "$@"

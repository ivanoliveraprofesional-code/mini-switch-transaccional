#!/bin/sh
# Postgres con TLS obligatorio (ADR 0018, segunda etapa). Postgres exige que la clave sea del usuario postgres con
# permisos 0600 (o de root con 0640), y un montaje de solo lectura (o un bind mount de Windows) no lo garantiza: se
# copia a un directorio propio antes de delegar en el entrypoint oficial. Material: /run/secrets/tls/{cert,key}.pem.
set -eu
dir=/var/lib/postgresql/tls
mkdir -p "$dir"
cp /run/secrets/tls/cert.pem "$dir/server.crt"
cp /run/secrets/tls/key.pem "$dir/server.key"
chown -R postgres:postgres "$dir"
chmod 0600 "$dir/server.key"
exec docker-entrypoint.sh "$@" \
  -c ssl=on -c ssl_cert_file="$dir/server.crt" -c ssl_key_file="$dir/server.key" \
  -c ssl_min_protocol_version=TLSv1.3 -c hba_file=/etc/mini-switch/postgres/pg_hba.conf

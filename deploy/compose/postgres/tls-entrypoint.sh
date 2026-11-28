#!/bin/sh
# Postgres con TLS obligatorio (ADR 0018, etapas 2 y 3). Postgres exige que la clave sea del usuario postgres con
# permisos 0600 (o de root con 0640), y un montaje de solo lectura (o un bind mount de Windows) no lo garantiza: se
# copia a un directorio propio antes de delegar en el entrypoint oficial. Material: /run/secrets/tls/{cert,key,ca}.pem.
# Certificado de cliente obligatorio contra la CA de servicios (ca.pem) y, si esta montado, el CRL de las CA del switch
# (/run/secrets/crl/crl.pem): Postgres lo relee con un reload (SIGHUP), que hace scripts/revoke-terminal.sh.
set -eu
dir=/var/lib/postgresql/tls
mkdir -p "$dir"
cp /run/secrets/tls/cert.pem "$dir/server.crt"
cp /run/secrets/tls/key.pem "$dir/server.key"
chown -R postgres:postgres "$dir"
chmod 0600 "$dir/server.key"
crl=""
if [ -f /run/secrets/crl/crl.pem ]; then
  crl="-c ssl_crl_file=/run/secrets/crl/crl.pem"
fi
# shellcheck disable=SC2086 # $crl se expande a dos argumentos a proposito
exec docker-entrypoint.sh "$@" \
  -c ssl=on -c ssl_cert_file="$dir/server.crt" -c ssl_key_file="$dir/server.key" \
  -c ssl_ca_file=/run/secrets/tls/ca.pem $crl \
  -c ssl_min_protocol_version=TLSv1.3 -c hba_file=/etc/mini-switch/postgres/pg_hba.conf \
  -c ident_file=/etc/mini-switch/postgres/pg_ident.conf

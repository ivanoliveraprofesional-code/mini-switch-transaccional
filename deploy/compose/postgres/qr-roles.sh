#!/bin/sh
# Rol de minimo privilegio de qr-service (Flyway, con el owner, le otorga permisos en V2).
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE ROLE qr_app LOGIN PASSWORD '${QR_APP_PASSWORD}';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SQL

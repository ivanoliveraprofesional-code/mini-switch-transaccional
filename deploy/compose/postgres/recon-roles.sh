#!/bin/sh
# Rol de minimo privilegio de clearing-recon (Flyway, con el owner, le otorga permisos en V2).
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE ROLE recon_app LOGIN PASSWORD '${RECON_APP_PASSWORD}';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SQL

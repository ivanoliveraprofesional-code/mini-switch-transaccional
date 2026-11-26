#!/bin/sh
# Roles de minimo privilegio de la base del emisor (arquitectura 7.5). Los crea el init de Postgres; Flyway (con el
# owner) les otorga permisos en V2/V4. Las contrasenias llegan por variables de entorno (scripts/dev-secrets.sh).
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE ROLE issuer_app LOGIN PASSWORD '${ISSUER_APP_PASSWORD}';
CREATE ROLE recon_ro LOGIN PASSWORD '${RECON_RO_PASSWORD}';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SQL

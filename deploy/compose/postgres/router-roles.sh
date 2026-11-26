#!/bin/sh
# Rol de minimo privilegio de switch-router (ADR 0027): Flyway, con el owner, le otorga permisos solo sobre el
# acumulado de STIP en V1.
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE ROLE router_app LOGIN PASSWORD '${ROUTER_APP_PASSWORD}';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
SQL

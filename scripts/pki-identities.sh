# shellcheck shell=bash
# Identidades mTLS del switch (ADR 0018): las mismas en la PKI local (scripts/dev-pki.sh) y en ACM Private CA
# (scripts/aws-pki.sh, M6). Se incluye con `source`; no se ejecuta solo.
services=(token-vault issuer-authorizer switch-router acquirer-gateway qr-service clearing-recon demo-provisioner ops
  kafka kafka-admin postgres-issuer postgres-vault postgres-qr postgres-recon postgres-router postgres-keycloak keycloak valkey)
terminals=(ATM00001 ATM00002)
# Terminales de la carga (spec M4): CARGA_TERMINALES=n agrega CARGA001..CARGAnnn (tools/load-generator, LoadCards).
for ((n = 1; n <= ${CARGA_TERMINALES:-0}; n++)); do terminals+=("$(printf 'CARGA%03d' "$n")"); done
# Una terminal por escenario de caos (spec M4): CAOS0001..CAOS0007 (tools/chaos-runner).
for n in 1 2 3 4 5 6 7; do terminals+=("CAOS000$n"); done
# Roles de base de cada servicio (los mismos nombres que crean los scripts de deploy/compose/postgres y el Compose).
# shellcheck disable=SC2034 # lo usan los scripts que incluyen este archivo
declare -A db_roles=(
  [issuer-authorizer]="issuer_app issuer_owner"
  [clearing-recon]="recon_ro recon_app recon_owner"
  [token-vault]="vault_owner"
  [switch-router]="router_app router_owner"
  [qr-service]="qr_app qr_owner"
  [demo-provisioner]="issuer_owner qr_owner"
  [keycloak]="keycloak_owner"
)

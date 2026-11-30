#!/usr/bin/env bash
# Certificados mTLS de ACM Private CA (M6, ADR 0035): las mismas identidades y archivos que scripts/dev-pki.sh, pero
# firmados por las dos CA privadas del Terraform (deploy/terraform). La clave se genera en local (tools/aws-ops); a la
# CA solo va el CSR. Tambien baja el CRL de las dos CA del bucket.
#
#   scripts/aws-pki.sh [directorio]   (por defecto target/aws/pki; el entorno AWS lo deja scripts/aws.sh)
#
# Lee los ARN de las CA y el bucket del CRL de `terraform output` (workspace actual de deploy/terraform).
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:-target/aws/pki}
# shellcheck source=scripts/pki-identities.sh
source scripts/pki-identities.sh
# shellcheck source=scripts/aws-ops-java.sh
source scripts/aws-ops-java.sh

tf() { terraform -chdir=deploy/terraform output -raw "$1"; }
export AWS_PKI_OUT="$out" AWS_PKI_SERVICES_CA="$(tf services_ca_arn)" AWS_PKI_TERMINALS_CA="$(tf terminals_ca_arn)" \
  AWS_PKI_CRL_BUCKET="$(tf crl_bucket)"
umask 077
mkdir -p "$out"

# Nombre interno de cada servicio en AWS (Cloud Map, M6b): <servicio>.<namespace>, ademas del corto.
ns=$(tf namespace 2>/dev/null || true)
# El material de cada tarea de ECS a su secreto (M6b): "servicio=arn,..."
AWS_PKI_TLS_SECRETS=$(terraform -chdir=deploy/terraform output -json tls_secret_arns 2>/dev/null \
  | tr -d '{}" \n\r' | sed 's/:arn/=arn/g' || true)
export AWS_PKI_TLS_SECRETS

identities() {
  local s t role
  for s in "${services[@]}"; do echo "$s services svc/$s 30 $s $s,${ns:+$s.$ns,}localhost"; done
  for t in "${terminals[@]}"; do echo "$t terminals terminal/$t 90 $t localhost"; done
  for s in "${!db_roles[@]}"; do
    for role in ${db_roles[$s]}; do echo "$s/db/$role services svc/$s 30 $role localhost"; done
  done
}

identities | aws_ops AwsPki

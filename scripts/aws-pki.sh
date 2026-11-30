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

tf() { terraform -chdir=deploy/terraform output -raw "$1"; }
export AWS_PKI_OUT="$out" AWS_PKI_SERVICES_CA="$(tf services_ca_arn)" AWS_PKI_TERMINALS_CA="$(tf terminals_ca_arn)" \
  AWS_PKI_CRL_BUCKET="$(tf crl_bucket)"
umask 077
mkdir -p "$out"

identities() {
  local s t role
  for s in "${services[@]}"; do echo "$s services svc/$s 30 $s $s,localhost"; done
  for t in "${terminals[@]}"; do echo "$t terminals terminal/$t 90 $t localhost"; done
  for s in "${!db_roles[@]}"; do
    for role in ${db_roles[$s]}; do echo "$s/db/$role services svc/$s 30 $role localhost"; done
  done
}

identities | ./mvnw -q -B -o -pl tools/aws-ops exec:java -Dexec.mainClass=dev.miniswitch.awsops.AwsPki

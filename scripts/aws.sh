#!/usr/bin/env bash
# M6 (spec M6-aws A11, ADR 0035): aws-emulator limpio -> terraform apply -> plan sin cambios -> certificados de ACM
# Private CA -> smoke tests con los adaptadores de los servicios -> terraform destroy. El emulador guarda todo en
# memoria: se descarta al final, pase lo que pase.
#
#   scripts/aws.sh            (etapa `aws` de scripts/pipeline.sh)
#
# Requisitos: Docker, terraform >= 1.11 en el PATH (en esta maquina D:\terraform) y `./mvnw install` hecho.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(pwd)
port=${AWS_EMULATOR_PORT:-9297}
name=mini-switch-aws-emulator
image=mini-switch/aws-emulator:local
work=target/aws
[[ -d /d/terraform ]] && export PATH="/d/terraform:$PATH"
command -v terraform >/dev/null || { echo "falta terraform (>= 1.11)"; exit 1; }
# Providers en una cache fuera del repo (en esta maquina, D:); sin telemetria de HashiCorp.
if [[ -z "${TF_PLUGIN_CACHE_DIR:-}" ]]; then
  if [[ -d /d/terraform ]]; then TF_PLUGIN_CACHE_DIR=/d/terraform/plugin-cache; else TF_PLUGIN_CACHE_DIR="$HOME/.terraform.d/plugin-cache"; fi
fi
mkdir -p "$TF_PLUGIN_CACHE_DIR"
# Las herramientas nativas de Windows (terraform, curl, java) no entienden /d/...: rutas D:/... si hay cygpath.
win() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
TF_PLUGIN_CACHE_DIR=$(win "$TF_PLUGIN_CACHE_DIR")
export TF_PLUGIN_CACHE_DIR CHECKPOINT_DISABLE=1 TF_IN_AUTOMATION=1
mkdir -p "$work/emulator"
rm -rf "$work/pki" "$work/emulator/$port"

docker image inspect "$image" >/dev/null 2>&1 || docker build -q -t "$image" deploy/aws-emulator >/dev/null
docker rm -f "$name" >/dev/null 2>&1 || true
host_dir=$(cd "$work/emulator" && pwd -W 2>/dev/null || pwd)
MSYS_NO_PATHCONV=1 docker run -d --name "$name" --memory=2g --memory-swap=2g -p "127.0.0.1:$port:$port" \
  -v "$host_dir:/home/emulator/.aws/emulator" "$image" -p "$port" >/dev/null
cleanup() { docker rm -f "$name" >/dev/null 2>&1 || true; }
trap cleanup EXIT

emu="$root/$work/emulator/$port"
emu=$(win "$emu")
for _ in $(seq 1 60); do
  [[ -f "$emu/ca.pem" ]] && curl -fsS --cacert "$emu/ca.pem" "https://127.0.0.1:$port/__admin/health" >/dev/null 2>&1 \
    && break
  sleep 1
done
curl -fsS --cacert "$emu/ca.pem" "https://127.0.0.1:$port/__admin/health" >/dev/null
echo "aws-emulator $(MSYS_NO_PATHCONV=1 docker exec "$name" aws-emulator -v | head -1 | awk '{print $2}') en 127.0.0.1:$port"

# El entorno que pide la guia del emulador (y nada de credenciales reales).
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_PROFILE
export AWS_ENDPOINT_URL="https://127.0.0.1:$port" AWS_SHARED_CREDENTIALS_FILE="$emu/emulator_credentials" \
  AWS_CONFIG_FILE="$emu/config" AWS_CA_BUNDLE="$emu/ca.pem" AWS_EC2_METADATA_DISABLED=true \
  AWS_DISABLE_HOST_PREFIX_INJECTION=true AWS_REGION=us-east-1 AWS_DEFAULT_REGION=us-east-1

# Workspace propio: el estado del emulador (efimero) nunca se mezcla con el de otra cuenta.
tf() { terraform -chdir=deploy/terraform "$@"; }
tf init -input=false -no-color >/dev/null
tf workspace select -or-create emulator >/dev/null
rm -f deploy/terraform/terraform.tfstate.d/emulator/terraform.tfstate*
# En los smoke tests el unico usuario del emulador hace de la tarea del vault (asume su rol, como ECS).
export TF_VAR_smoke_principal_arn="arn:aws:iam::000000000000:user/emulator"
tf apply -auto-approve -input=false -no-color | grep -E "^Apply complete"
if ! tf plan -detailed-exitcode -input=false -no-color >"$work/plan.txt" 2>&1; then
  echo "el segundo plan no esta vacio (Terraform no es idempotente):"; grep -E "^\s+[~+-] " "$work/plan.txt" | head -20
  exit 1
fi
echo "plan sin cambios despues del apply"

scripts/aws-pki.sh "$work/pki" | tail -2

SMOKE_KMS_ALIAS=$(tf output -raw vault_kms_key_alias) SMOKE_VAULT_ROLE=$(tf output -raw token_vault_role_arn)   SMOKE_RECON_ROLE=$(tf output -raw clearing_recon_role_arn) SMOKE_CLEARING_BUCKET=$(tf output -raw clearing_bucket) \
  SMOKE_PKI_DIR="$work/pki" SMOKE_SECRETS=$(tf output -json secret_arns | tr -d '{}"' | tr ',' '\n' | cut -d: -f2- | paste -sd,) \
  ./mvnw -q -B -o -pl tools/aws-ops exec:java -Dexec.mainClass=dev.miniswitch.awsops.AwsSmoke

# Destroy: todo se borra salvo las versiones retenidas del archivo de clearing (COMPLIANCE): ni Terraform ni la cuenta
# pueden borrarlas antes de que venza la retencion. Eso tambien se verifica.
if tf destroy -auto-approve -input=false -no-color >"$work/destroy.txt" 2>&1; then
  echo "destroy borro el bucket de clearing con versiones retenidas: Object Lock no protege"; exit 1
fi
left=$(tf state list)
if [[ "$left" != "aws_s3_bucket.clearing" ]]; then
  echo "destroy dejo recursos de mas:"; echo "$left"; tail -20 "$work/destroy.txt"; exit 1
fi
echo "destroy: todo borrado salvo el bucket de clearing con versiones retenidas (COMPLIANCE)"
tf workspace select default >/dev/null
echo "AWS OK"

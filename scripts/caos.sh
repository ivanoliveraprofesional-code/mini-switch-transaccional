#!/usr/bin/env bash
# Caos (spec M4, ADR 0031): Compose desde cero con el overlay de Toxiproxy (deploy/compose/caos.yaml), alta de las
# tarjetas del demo y los escenarios C1-C7 de tools/chaos-runner, cada uno con el verificador de invariantes.
#
#   scripts/caos.sh                # deja el Compose de caos levantado (para revisar Grafana o reintentar)
#   scripts/pipeline.sh caos       # lo mismo como etapa
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source deploy/compose/.env; set +a
out=${CAOS_SALIDA:-target/pipeline}
pki=deploy/compose/pki
pki_dir=$(cd "$pki" && (pwd -W 2>/dev/null || pwd))
compose=(docker compose -f deploy/compose/compose.yaml -f deploy/compose/caos.yaml)
docker() { MSYS_NO_PATHCONV=1 command docker "$@"; }
mkdir -p "$out"

echo "--- certificados (alias -caos y terminales CAOS000n) y Compose de caos desde cero"
bash scripts/dev-pki.sh >/dev/null
"${compose[@]}" down -v >/dev/null 2>&1 || true
"${compose[@]}" up -d --wait > "$out/caos-up.log" 2>&1 || { tail -20 "$out/caos-up.log"; exit 1; }

echo "--- alta de tarjetas (con y sin PIN)"
DEMO_SIN_BUILD=1 DEMO_SOLO_ALTA=1 bash scripts/demo.sh | tail -3

echo "--- escenarios"
d="$pki_dir/demo-provisioner/db/issuer_owner"
ISSUER_DB_URL="jdbc:postgresql://127.0.0.1:15432/issuer?sslmode=verify-full&sslrootcert=$pki_dir/ca/services-ca.crt&sslfactory=dev.miniswitch.tls.jdbc.PemSslSocketFactory&sslcert=$d/cert.pem&sslkey=$d/key.pem" \
  ISSUER_DB_USER=issuer_owner ISSUER_DB_PASSWORD="$ISSUER_DB_OWNER_PASSWORD" \
  ./mvnw -q -B -o -pl tools/chaos-runner exec:java -Dexec.mainClass=dev.miniswitch.caos.ChaosRunner \
  -Dexec.args="$pki $out/caos.json"

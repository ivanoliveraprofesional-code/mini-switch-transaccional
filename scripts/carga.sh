#!/usr/bin/env bash
# Carga contra el Compose levantado (spec M4, ADR 0031): terminales CARGAnnn en paralelo por mTLS, despues
# conciliacion del dia y verificador de invariantes. Pasa si I1-I6 se cumplen y los errores inesperados (91, 96,
# conexiones caidas) no superan el 0,1 %; TPS y p99 se reportan contra la meta (500 TPS, p99 < 300 ms) sin cortar.
#
#   scripts/carga.sh                         # 50 terminales, 120 s (CARGA_TERMINALES, CARGA_SEGUNDOS, CARGA_RAMPA)
#   scripts/pipeline.sh carga                # lo mismo como etapa (despues de dast si se piden juntas)
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source deploy/compose/.env; set +a
n=${CARGA_TERMINALES:-50} dur=${CARGA_SEGUNDOS:-120} ramp=${CARGA_RAMPA:-20} out=${CARGA_SALIDA:-target/pipeline}
pki=deploy/compose/pki
pki_dir=$(cd "$pki" && (pwd -W 2>/dev/null || pwd))
mkdir -p "$out"

curl_as() {   # como en demo.sh: curl con OpenSSL dentro de la red del Compose
  local who=$1; shift
  MSYS_NO_PATHCONV=1 docker run --rm -i --network mini-switch_app -v "$pki_dir:/pki:ro" curlimages/curl:8.11.1 \
    --cacert /pki/ca/services-ca.crt --cert "/pki/$who/cert.pem" --key "/pki/$who/key.pem" "$@"
}
db_tls() {
  local d="$pki_dir/demo-provisioner/db/$1"
  echo "sslmode=verify-full&sslrootcert=$pki_dir/ca/services-ca.crt&sslfactory=dev.miniswitch.tls.jdbc.PemSslSocketFactory&sslcert=$d/cert.pem&sslkey=$d/key.pem"
}

echo "--- certificados de $n terminales de carga y alta de $((n * 10)) tarjetas"
CARGA_TERMINALES=$n bash scripts/dev-pki.sh >/dev/null
DEMO_SOLO_ALTA=1 CARGA_TARJETAS=$((n * 10)) bash scripts/demo.sh | tail -1

echo "--- carga: $n terminales, ${dur} s (+${ramp} s de rampa)"
./mvnw -q -B -o -pl tools/load-generator exec:java -Dexec.mainClass=dev.miniswitch.load.LoadGenerator \
  -Dexec.args="localhost 8583 $n $dur $ramp $pki 0 $out/carga.json"

echo "--- drenaje (reversos del SAF y outbox) y conciliacion del dia"
sleep "${CARGA_DRENAJE:-30}"
today=$(TZ=America/Argentina/Buenos_Aires date +%F)
curl_as ops -sf -X POST "https://clearing-recon:8093/internal/v1/clearing/$today/run" >/dev/null
curl_as ops -sf "https://clearing-recon:8093/internal/v1/clearing/$today" > "$out/carga-conciliacion.json"

echo "--- invariantes"
rc=0
ISSUER_DB_URL="jdbc:postgresql://127.0.0.1:15432/issuer?$(db_tls issuer_owner)" ISSUER_DB_USER=issuer_owner \
  ISSUER_DB_PASSWORD="$ISSUER_DB_OWNER_PASSWORD" \
  ./mvnw -q -B -o -pl tools/invariant-checker exec:java -Dexec.mainClass=dev.miniswitch.invariants.InvariantCheckerMain \
  -Dexec.args="$out/carga.json $out/carga-conciliacion.json" || rc=1

rate=$(grep -oE '"unexpectedRate" *: *[0-9.Ee+-]+' "$out/carga.json" | grep -oE '[0-9.Ee+-]+$')
if awk -v r="$rate" 'BEGIN { exit !(r > 0.001) }'; then
  echo "errores inesperados: $rate (tope 0,001)"; rc=1
fi
exit $rc

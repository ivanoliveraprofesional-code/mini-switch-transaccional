#!/usr/bin/env bash
# Carga contra el Compose levantado (spec M4, ADR 0031), en dos fases, y despues conciliacion e invariantes:
#   1. regresion (la que decide): CARGA_TERMINALES terminales a CARGA_TPS fijos, por debajo del techo medido. Los
#      errores inesperados (91, 96, conexiones caidas) no pueden pasar del 0,1 %.
#   2. saturacion (solo reporta, CARGA_SATURACION=0 la saltea): CARGA_SAT_TERMINALES sin ritmo, el techo contra la
#      meta del diseno (500 TPS, p99 < 300 ms). Sus 91/96 son esperables: se satura a proposito.
# Los invariantes I1-I6 se exigen sobre todo lo que dejaron las dos fases (tambien los 91 de la saturacion).
#
#   scripts/carga.sh              # 30 terminales a 15 TPS 120 s + saturacion con 50 (CARGA_SEGUNDOS, CARGA_RAMPA)
#   scripts/pipeline.sh carga     # lo mismo como etapa (despues de dast y caos si se piden juntas)
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source deploy/compose/.env; set +a
n=${CARGA_TERMINALES:-30} tps=${CARGA_TPS:-15} sat=${CARGA_SAT_TERMINALES:-50}
dur=${CARGA_SEGUNDOS:-120} ramp=${CARGA_RAMPA:-20} out=${CARGA_SALIDA:-target/pipeline}
total=$(( sat > n ? sat : n ))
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

echo "--- certificados de $total terminales de carga y alta de $((total * 10)) tarjetas"
CARGA_TERMINALES=$total bash scripts/dev-pki.sh >/dev/null
DEMO_SOLO_ALTA=1 CARGA_TARJETAS=$((total * 10)) bash scripts/demo.sh | tail -1

gen() {   # gen <terminales> <tps> <salida>
  ./mvnw -q -B -o -pl tools/load-generator exec:java -Dexec.mainClass=dev.miniswitch.load.LoadGenerator \
    -Dexec.args="localhost 8583 $1 $dur $ramp $pki $2 $3"
}
echo "--- 1. regresion: $n terminales a $tps TPS, ${dur} s (+${ramp} s de rampa)"
gen "$n" "$tps" "$out/carga.json"
informes=("$out/carga.json")
if [[ "${CARGA_SATURACION:-1}" == 1 ]]; then
  echo "--- 2. saturacion (solo reporta): $sat terminales sin ritmo"
  gen "$sat" 0 "$out/carga-saturacion.json" | sed 's/^carga:/saturacion:/'
  informes+=("$out/carga-saturacion.json")
fi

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
  -Dexec.args="$out/carga-conciliacion.json ${informes[*]}" || rc=1

rate=$(grep -oE '"unexpectedRate" *: *[0-9.Ee+-]+' "$out/carga.json" | grep -oE '[0-9.Ee+-]+$')
if awk -v r="$rate" 'BEGIN { exit !(r > 0.001) }'; then
  echo "errores inesperados en la regresion: $rate (tope 0,001)"; rc=1
fi
exit $rc

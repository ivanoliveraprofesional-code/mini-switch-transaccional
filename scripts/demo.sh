#!/usr/bin/env bash
# Demo local sobre el entorno Compose: alta de tarjetas de prueba y retiros desde el simulador de terminal ATM.
# Requisitos: deploy/compose/.env (scripts/dev-secrets.sh), deploy/compose/pki (scripts/dev-pki.sh) y el stack
# levantado (docker compose ... up -d). Todo va por mTLS (ADR 0018): cada actor usa su propio certificado.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source deploy/compose/.env; set +a
pki=deploy/compose/pki
# tls <identidad>: variables SWITCH_TLS_* de esa identidad (para el provisionador y el simulador)
tls() { echo "SWITCH_TLS_CERT=$pki/$1/cert.pem SWITCH_TLS_KEY=$pki/$1/key.pem SWITCH_TLS_CA=$pki/$1/ca.pem"; }
# curl como <identidad> (o "wallet": sin certificado ni token, para mostrar el 401; la wallet real es
# tools/wallet-client). Corre en un contenedor dentro de la
# red del Compose: habla con los servicios por su nombre DNS (el de su certificado) y usa OpenSSL en cualquier SO (el
# curl de Windows usa Schannel, que no acepta certificados de cliente PEM).
pki_dir=$(cd "$pki" && (pwd -W 2>/dev/null || pwd))
curl_as() {
  local who=$1; shift
  local auth=(--cacert /pki/ca/services-ca.crt)
  [[ $who != wallet ]] && auth+=(--cert "/pki/$who/cert.pem" --key "/pki/$who/key.pem")
  if [[ "${DEMO_K8S:-0}" == 1 ]]; then
    # En Kubernetes (scripts/k8s.sh): el pod toolbox, en las redes de las terminales y de ops, con su material
    # montado en /pki/<identidad> (sin las claves de las CA).
    auth[1]=/pki/ops/ca.pem
    MSYS_NO_PATHCONV=1 kubectl -n mini-switch exec -i toolbox -- curl "${auth[@]}" "$@"
    return
  fi
  MSYS_NO_PATHCONV=1 docker run --rm -i --network mini-switch_app -v "$pki_dir:/pki:ro" curlimages/curl:8.11.1 \
    "${auth[@]}" "$@"
}

# DEMO_SIN_BUILD=1 (pipeline): ya los instalo la etapa compilar; no recompilar mientras otra etapa usa el mismo target/.
[[ "${DEMO_SIN_BUILD:-0}" == 1 ]] ||   ./mvnw -q -B -pl tools/demo-provisioner,services/terminal-simulator,tools/wallet-client -am install -DskipTests -Djacoco.skip=true
# Las bases solo aceptan TLS con certificado de cliente del rol + contrasena (ADR 0018 etapa 3): el provisionador
# presenta su certificado de base para cada owner y verifica el del servidor contra la CA de servicios.
db_tls() {
  local d="$pki_dir/demo-provisioner/db/$1"
  echo "sslmode=verify-full&sslrootcert=$pki_dir/ca/services-ca.crt&sslfactory=dev.miniswitch.tls.jdbc.PemSslSocketFactory&sslcert=$d/cert.pem&sslkey=$d/key.pem"
}
env $(tls demo-provisioner) VAULT_URL=https://127.0.0.1:18091 \
  ISSUER_DB_URL="jdbc:postgresql://127.0.0.1:15432/issuer?$(db_tls issuer_owner)" \
  QR_DB_URL="jdbc:postgresql://127.0.0.1:15433/qr?$(db_tls qr_owner)" \
  ./mvnw -q -B -pl tools/demo-provisioner exec:java -Dexec.mainClass=dev.miniswitch.demo.DemoProvisioner
# DEMO_SOLO_ALTA=1 (scripts/carga.sh): solo el alta de tarjetas (con CARGA_TARJETAS, tambien las de la carga).
[[ "${DEMO_SOLO_ALTA:-0}" == 1 ]] && exit 0

echo "--- 3 retiros de 100,00 ARS desde ATM00001 (PIN 1234), por mTLS con el certificado de la terminal"
env $(tls ATM00001) ./mvnw -q -B -pl services/terminal-simulator exec:java \
  -Dexec.mainClass=dev.miniswitch.simulator.SimulatorMain \
  -Dexec.args="localhost 8583 ATM00001 3 10000 $(( $(date +%s) % 900000 + 1 ))"
echo "--- QR (M3): la wallet W-DEMO-1 pide 50,00 ARS, la terminal ATM00001 escanea y dispensa"
qr_api=https://qr-service:8092
field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/"; }
# La wallet (tools/wallet-client, ADR 0019): login FAPI 2.0 en el realm (PAR, PKCE, private_key_jwt, DPoP) como
# wallet-demo-1 y el pedido con su token DPoP. Corre en el host: el realm y qr-service estan publicados en 127.0.0.1.
echo -n "sin token -> HTTP "
curl_as wallet -s -o /dev/null -w '%{http_code}\n' -X POST "$qr_api/v1/wallets/W-DEMO-1/qr/withdrawals" \
  -H 'Content-Type: application/json' -d '{"amountMinor":5000,"currency":"032"}'
created=$(WALLET_USER=wallet-demo-1 WALLET_PASSWORD="$WALLET_DEMO_PASSWORD" WALLET_CA="$pki/ca/services-ca.crt" \
  WALLET_CLIENT_KEY="$pki/wallet-app/key.pem" WALLET_CLIENT_CERT="$pki/wallet-app/cert.pem" \
  ./mvnw -q -B -o -pl tools/wallet-client exec:java -Dexec.mainClass=dev.miniswitch.wallet.WalletClient \
  -Dexec.args="https://localhost:8443/realms/mini-switch https://localhost:8092 W-DEMO-1 withdrawal 5000" | tail -1)
session=$(echo "$created" | field sessionId)
qr=$(echo "$created" | field qr)
echo "sesion $session"
curl_as ATM00001 -sf -X POST "$qr_api/v1/terminals/ATM00001/qr/scan" -H 'Content-Type: application/json' \
  -d "{\"qr\":\"$qr\"}" | field state | sed 's/^/escaneo -> /'; echo
curl_as ATM00001 -sf -X POST "$qr_api/v1/terminals/ATM00001/qr/sessions/$session/dispense" \
  -H 'Content-Type: application/json' -d '{"dispensed":true}' | field state | sed 's/^/dispensado -> /'; echo
echo -n "segundo escaneo del mismo QR (desde ATM00002) -> HTTP "
curl_as ATM00002 -s -o /dev/null -w '%{http_code}\n' -X POST "$qr_api/v1/terminals/ATM00002/qr/scan" \
  -H 'Content-Type: application/json' -d "{\"qr\":\"$qr\"}"
echo -n "ATM00002 intentando operar en nombre de ATM00001 -> HTTP "
curl_as ATM00002 -s -o /dev/null -w '%{http_code}\n' -X POST "$qr_api/v1/terminals/ATM00001/qr/scan" \
  -H 'Content-Type: application/json' -d "{\"qr\":\"$qr\"}"
echo "--- clearing y conciliacion (M5) del dia: captura, cadena de hash, archivo anclado, excepciones"
today=$(TZ=America/Argentina/Buenos_Aires date +%F)
curl_as ops -sf -X POST "https://clearing-recon:8093/internal/v1/clearing/$today/run" \
  | sed -E 's/.*"chainValid":([a-z]+).*"captured":([0-9]+).*"fileName":"([^"]*)".*"fileLines":([0-9]+).*"exceptions":([0-9]+).*/cadena valida=\1  capturados=\2  archivo=\3 (\4 renglones)  excepciones=\5/'
echo "(sin journal de la terminal cargado, los retiros del dia quedan como TERMINAL_SIN_REPORTE: es lo esperado)"
echo "Grafana: http://127.0.0.1:3000 (admin / GRAFANA_ADMIN_PASSWORD de deploy/compose/.env) -> Mini Switch"

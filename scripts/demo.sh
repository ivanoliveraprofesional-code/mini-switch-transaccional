#!/usr/bin/env bash
# Demo local sobre el entorno Compose: alta de tarjetas de prueba y retiros desde el simulador de terminal ATM.
# Requisitos: deploy/compose/.env (scripts/dev-secrets.sh) y el stack levantado (docker compose ... up -d).
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source deploy/compose/.env; set +a

./mvnw -q -B -pl tools/demo-provisioner,services/terminal-simulator -am install -DskipTests -Djacoco.skip=true
./mvnw -q -B -pl tools/demo-provisioner exec:java -Dexec.mainClass=dev.miniswitch.demo.DemoProvisioner

echo "--- 3 retiros de 100,00 ARS desde ATM00001 (PIN 1234)"
./mvnw -q -B -pl services/terminal-simulator exec:java -Dexec.mainClass=dev.miniswitch.simulator.SimulatorMain \
  -Dexec.args="127.0.0.1 8583 ATM00001 3 10000 $(( $(date +%s) % 900000 + 1 ))"
echo "--- QR (M3): la wallet W-DEMO-1 pide 50,00 ARS, la terminal ATM00001 escanea y dispensa"
qr_api=http://127.0.0.1:8092
field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/"; }
created=$(curl -sf -X POST "$qr_api/v1/wallets/W-DEMO-1/qr/withdrawals" -H 'Content-Type: application/json' \
  -d '{"amountMinor":5000,"currency":"032"}')
session=$(echo "$created" | field sessionId)
qr=$(echo "$created" | field qr)
echo "sesion $session"
curl -sf -X POST "$qr_api/v1/terminals/ATM00001/qr/scan" -H 'Content-Type: application/json' \
  -d "{\"qr\":\"$qr\"}" | field state | sed 's/^/escaneo -> /'; echo
curl -sf -X POST "$qr_api/v1/terminals/ATM00001/qr/sessions/$session/dispense" -H 'Content-Type: application/json' \
  -d '{"dispensed":true}' | field state | sed 's/^/dispensado -> /'; echo
echo -n "segundo escaneo del mismo QR -> HTTP "
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$qr_api/v1/terminals/ATM00002/qr/scan" \
  -H 'Content-Type: application/json' -d "{\"qr\":\"$qr\"}"
echo "--- clearing y conciliacion (M5) del dia: captura, cadena de hash, archivo anclado, excepciones"
today=$(TZ=America/Argentina/Buenos_Aires date +%F)
curl -sf -X POST "http://127.0.0.1:8093/internal/v1/clearing/$today/run" \
  | sed -E 's/.*"chainValid":([a-z]+).*"captured":([0-9]+).*"fileName":"([^"]*)".*"fileLines":([0-9]+).*"exceptions":([0-9]+).*/cadena valida=\1  capturados=\2  archivo=\3 (\4 renglones)  excepciones=\5/'
echo "(sin journal de la terminal cargado, los retiros del dia quedan como TERMINAL_SIN_REPORTE: es lo esperado)"
echo "Grafana: http://127.0.0.1:3000 (admin / GRAFANA_ADMIN_PASSWORD de deploy/compose/.env) -> Mini Switch"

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
  -Dexec.args="127.0.0.1 8583 ATM00001 3 10000"
echo "Grafana: http://127.0.0.1:3000 (admin / GRAFANA_ADMIN_PASSWORD de deploy/compose/.env) -> Mini Switch"

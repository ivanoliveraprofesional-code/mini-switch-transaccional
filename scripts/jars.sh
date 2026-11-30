#!/usr/bin/env bash
# Deja los JAR ejecutables de los servicios en target/jars/<servicio>.jar: el contexto `jars` de docker-bake.hcl.
# Las imagenes NO compilan (ADR 0028): empaquetan el JAR que ya construyo (y probo) Maven.
#
#   ./mvnw -DskipTests package && scripts/jars.sh && docker buildx bake
#   scripts/pipeline.sh imagenes          # lo mismo (la etapa compilar va sola antes)
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p target/jars
for s in acquirer-gateway switch-router issuer-authorizer token-vault qr-service clearing-recon; do
  jar=$(ls services/$s/target/$s-*-exec.jar 2>/dev/null | head -1 || true)
  [[ -n "$jar" ]] || { echo "falta el JAR de $s: correr antes ./mvnw -DskipTests package" >&2; exit 1; }
  cp "$jar" "target/jars/$s.jar"
done
# El sidecar de ECS (M6b): no es un servicio del switch, pero se empaqueta igual (Spring Boot, mismo Dockerfile)
jar=$(ls tools/pki-sync/target/pki-sync-*-exec.jar 2>/dev/null | head -1 || true)
[[ -n "$jar" ]] || { echo "falta el JAR de pki-sync: correr antes ./mvnw -DskipTests package" >&2; exit 1; }
cp "$jar" target/jars/pki-sync.jar
# El principal builder del broker (imagen mini-switch/kafka)
cp libs/kafka-spiffe-principal/target/kafka-spiffe-principal.jar target/jars/ \
  || { echo "falta libs/kafka-spiffe-principal/target/kafka-spiffe-principal.jar" >&2; exit 1; }

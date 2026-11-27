#!/bin/bash
# Arranque del broker con server.properties propio (ADR 0018): el script de la imagen oficial exige keystores JKS con
# credenciales en archivos apenas ve un listener SSL; aca se usa PEM y la configuracion queda versionada y explicita.
# Uso: tls-start.sh [--override clave=valor ...]   (p. ej. advertised.listeners en los tests)
set -euo pipefail
config=/etc/mini-switch/kafka/server.properties
# Broker de un nodo para desarrollo y tests: ID de cluster fijo. --ignore-formatted: idempotente al reiniciar.
/opt/kafka/bin/kafka-storage.sh format --ignore-formatted -t "${CLUSTER_ID:-bWluaS1zd2l0Y2gtZGV2}" -c "$config" >/dev/null
exec /opt/kafka/bin/kafka-server-start.sh "$config" "$@"

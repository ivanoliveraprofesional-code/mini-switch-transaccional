#!/bin/bash
# Arranque del broker con server.properties propio (ADR 0018): el script de la imagen oficial exige keystores JKS con
# credenciales en archivos apenas ve un listener SSL; aca se usa PEM y la configuracion queda versionada y explicita.
#
# Credenciales SCRAM (etapa 3): KAFKA_SCRAM_CREDENTIALS="servicio=contrasena servicio=contrasena ..." (del .env local,
# nunca en el repo). Se crean al formatear el almacenamiento; un broker ya formateado conserva las suyas.
# Uso: tls-start.sh [--override clave=valor ...]   (p. ej. advertised.listeners en los tests)
set -euo pipefail
config=/etc/mini-switch/kafka/server.properties
: "${KAFKA_SCRAM_CREDENTIALS:?faltan las credenciales SCRAM de los servicios (KAFKA_SCRAM_CREDENTIALS)}"
scram=()
for pair in $KAFKA_SCRAM_CREDENTIALS; do
  name=${pair%%=*}
  password=${pair#*=}
  [[ -n "$name" && -n "$password" && "$name" != "$pair" ]] || { echo "credencial SCRAM mal formada" >&2; exit 1; }
  scram+=(--add-scram "SCRAM-SHA-512=[name=$name,password=$password]")
done
# Broker de un nodo para desarrollo y tests: ID de cluster fijo. --ignore-formatted: idempotente al reiniciar.
/opt/kafka/bin/kafka-storage.sh format --ignore-formatted -t "${CLUSTER_ID:-bWluaS1zd2l0Y2gtZGV2}" -c "$config" \
  "${scram[@]}" >/dev/null
unset KAFKA_SCRAM_CREDENTIALS
exec /opt/kafka/bin/kafka-server-start.sh "$config" "$@"

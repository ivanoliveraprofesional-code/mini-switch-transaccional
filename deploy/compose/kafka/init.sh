#!/bin/bash
# Topics y ACL del switch (ADR 0018), con la identidad kafka-admin (super usuario del broker). Idempotente.
# Denegar por defecto: cada servicio puede exactamente lo que necesita y nada mas.
#   gateway  escribe auth.requests y auth.reversals; lee auth.responses (grupos gateway-replies-*)
#   router   lee auth.requests, auth.reversals y auth.advices; escribe auth.responses, auth.advices y las DLT
#   emisor   escribe ledger.events (outbox)
#   recon    lee ledger.events (grupo clearing-recon)
#   terminal.status (ADR 0030, compactado): escriben gateway y recon; leen gateway, qr-service y recon, sin grupo
# Uso: KAFKA_ADMIN_PASSWORD=<scram de kafka-admin> [TLS_DIR=<material de kafka-admin>] init.sh <bootstrap>
#      (por defecto /run/secrets/tls y kafka:9092). Entra como los servicios: certificado + SCRAM (ADR 0018 etapa 3).
set -euo pipefail
bootstrap=${1:-kafka:9092}
bin=/opt/kafka/bin
tls=${TLS_DIR:-/run/secrets/tls}   # material de kafka-admin
: "${KAFKA_ADMIN_PASSWORD:?falta la contrasena SCRAM de kafka-admin (KAFKA_ADMIN_PASSWORD)}"
cfg=$(mktemp)
chmod 600 "$cfg"
cat > "$cfg" <<EOF
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="kafka-admin" password="$KAFKA_ADMIN_PASSWORD";
ssl.keystore.type=PEM
ssl.keystore.location=$tls/bundle.pem
ssl.truststore.type=PEM
ssl.truststore.location=$tls/ca.pem
ssl.enabled.protocols=TLSv1.3
EOF

until "$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --list >/dev/null 2>&1; do sleep 2; done
for t in auth.responses auth.reversals auth.advices ledger.events; do
  "$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --create --if-not-exists \
    --topic "$t" --partitions 3 --replication-factor 1
done
# auth.requests: el router procesa cada particion en serie contra el emisor, asi que las particiones son el techo de
# concurrencia (spec M4: con 3 la carga medio 5 TPS). El orden por tarjeta se mantiene (clave = token).
requests_partitions=${AUTH_REQUESTS_PARTITIONS:-24}
"$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --create --if-not-exists \
  --topic auth.requests --partitions "$requests_partitions" --replication-factor 1
# Un topic de una version anterior (3 particiones) se amplia; nunca se achica.
"$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --alter --topic auth.requests \
  --partitions "$requests_partitions" >/dev/null 2>&1 || true
# Estado de las terminales: compactado (la ultima foto por terminal es su estado) y sin borrado por tiempo.
"$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --create --if-not-exists   --topic terminal.status --partitions 3 --replication-factor 1   --config cleanup.policy=compact --config retention.ms=-1 --config min.compaction.lag.ms=60000
for t in auth.reversals.DLT auth.advices.DLT; do
  "$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --create --if-not-exists \
    --topic "$t" --partitions 1 --replication-factor 1
done

acl() { "$bin/kafka-acls.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --add "$@" >/dev/null; }
# gateway
acl --allow-principal User:acquirer-gateway --producer --topic auth.requests --topic auth.reversals
acl --allow-principal User:acquirer-gateway --consumer --topic auth.responses \
    --group gateway-replies- --resource-pattern-type prefixed
# router (las DLT las escribe el DeadLetterPublishingRecoverer)
acl --allow-principal User:switch-router --consumer --topic auth.requests --group switch-router
acl --allow-principal User:switch-router --consumer --topic auth.reversals --group switch-router-reversals
acl --allow-principal User:switch-router --consumer --topic auth.advices --group switch-router-advices
acl --allow-principal User:switch-router --producer --topic auth.responses --topic auth.advices \
    --topic auth.reversals.DLT --topic auth.advices.DLT
# emisor y conciliacion
acl --allow-principal User:issuer-authorizer --producer --topic ledger.events
acl --allow-principal User:clearing-recon --consumer --topic ledger.events --group clearing-recon
# estado de las terminales: lectura sin grupo (assign) => solo Read y Describe sobre el topic
for p in acquirer-gateway qr-service clearing-recon; do
  acl --allow-principal "User:$p" --operation Read --operation Describe --topic terminal.status
done
acl --allow-principal User:acquirer-gateway --producer --topic terminal.status
acl --allow-principal User:clearing-recon --producer --topic terminal.status
echo "kafka-init: topics y ACL listos"
rm -f "$cfg"

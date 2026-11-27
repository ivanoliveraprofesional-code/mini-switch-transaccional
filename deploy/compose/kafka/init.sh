#!/bin/bash
# Topics y ACL del switch (ADR 0018), con la identidad kafka-admin (super usuario del broker). Idempotente.
# Denegar por defecto: cada servicio puede exactamente lo que necesita y nada mas.
#   gateway  escribe auth.requests y auth.reversals; lee auth.responses (grupos gateway-replies-*)
#   router   lee auth.requests, auth.reversals y auth.advices; escribe auth.responses, auth.advices y las DLT
#   emisor   escribe ledger.events (outbox)
#   recon    lee ledger.events (grupo clearing-recon)
# Uso: [TLS_DIR=<material de kafka-admin>] init.sh <bootstrap>   (por defecto /run/secrets/tls y kafka:9092)
set -euo pipefail
bootstrap=${1:-kafka:9092}
bin=/opt/kafka/bin
tls=${TLS_DIR:-/run/secrets/tls}   # material de kafka-admin
cfg=$(mktemp)
cat > "$cfg" <<EOF
security.protocol=SSL
ssl.keystore.type=PEM
ssl.keystore.location=$tls/bundle.pem
ssl.truststore.type=PEM
ssl.truststore.location=$tls/ca.pem
ssl.enabled.protocols=TLSv1.3
EOF

until "$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --list >/dev/null 2>&1; do sleep 2; done
for t in auth.requests auth.responses auth.reversals auth.advices ledger.events; do
  "$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" --command-config "$cfg" --create --if-not-exists \
    --topic "$t" --partitions 3 --replication-factor 1
done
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
echo "kafka-init: topics y ACL listos"
rm -f "$cfg"

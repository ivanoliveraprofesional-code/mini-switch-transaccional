#!/usr/bin/env bash
# M6b (spec M6b-despliegue B6-B8, ADR 0036): el switch completo en Kubernetes con Helm, en un cluster kind limpio.
#   1. kind + las imagenes del switch cargadas (las construye la etapa imagenes; aca no se compila nada)
#   2. Secrets y ConfigMaps desde los MISMOS archivos que el Compose (deploy/compose/.env, pki/, postgres/, kafka/...)
#   3. helm install --wait (todos los pods listos, el Job de Kafka completo), Pod Security "restricted" forzado
#   4. la demo (scripts/demo.sh) por port-forward a los mismos puertos del Compose: retiros, QR, clearing
#   5. NetworkPolicy por la negativa: desde las redes de qr-service, la base del vault no responde (y la suya si)
# El cluster se borra al final, pase lo que pase. Usa los puertos del Compose: lo baja antes.
#
#   scripts/k8s.sh            (etapa k8s de scripts/pipeline.sh)
set -euo pipefail
cd "$(dirname "$0")/.."
root=$(pwd)
cluster=mini-switch
ns=mini-switch
work=target/k8s
for d in /d/kind "/d/Program Files/Helm"; do [[ -d "$d" ]] && export PATH="$d:$PATH"; done
for t in kind helm kubectl docker; do command -v "$t" >/dev/null || { echo "falta $t"; exit 1; }; done
mkdir -p "$work"
export KUBECONFIG="$root/$work/kubeconfig"
command -v cygpath >/dev/null && KUBECONFIG=$(cygpath -m "$KUBECONFIG")

bash scripts/dev-secrets.sh >/dev/null
bash scripts/dev-pki.sh >/dev/null
docker compose -f deploy/compose/compose.yaml down --remove-orphans >/dev/null 2>&1 || true

pf_pids=()
cleanup() {
  for p in "${pf_pids[@]}"; do kill "$p" 2>/dev/null || true; done
  [[ "${K8S_CONSERVAR:-0}" == 1 ]] || kind delete cluster --name "$cluster" >/dev/null 2>&1 || true
}
trap cleanup EXIT

kind delete cluster --name "$cluster" >/dev/null 2>&1 || true
kind create cluster --name "$cluster" --wait 120s >/dev/null
echo "kind $(kind version | awk '{print $2}'): cluster $cluster listo"

images=(mini-switch/acquirer-gateway mini-switch/token-vault mini-switch/issuer-authorizer mini-switch/switch-router
  mini-switch/qr-service mini-switch/clearing-recon mini-switch/kafka mini-switch/keycloak)
for i in "${images[@]}"; do
  docker image inspect "$i:0.1.0-SNAPSHOT" >/dev/null 2>&1 || { echo "falta la imagen $i (etapa imagenes)"; exit 1; }
done
third=(postgres:17-alpine valkey/valkey:9.2.1-alpine curlimages/curl:8.11.1)
for i in "${third[@]}"; do docker image inspect "$i" >/dev/null 2>&1 || docker pull -q "$i" >/dev/null; done
kind load docker-image --name "$cluster" "${images[@]/%/:0.1.0-SNAPSHOT}" "${third[@]}" >/dev/null
echo "imagenes cargadas en el nodo"

k() { kubectl -n "$ns" "$@"; }
kubectl create namespace "$ns" >/dev/null
# Pod Security "restricted" forzado por el API server: un manifiesto que no cumple, no entra (spec M6b B6).
kubectl label namespace "$ns" pod-security.kubernetes.io/enforce=restricted \
  pod-security.kubernetes.io/enforce-version=latest >/dev/null

# Secretos: el .env del Compose + el certificado del cliente OAuth de la wallet (pki/keycloak/wallet-client.env)
pki=deploy/compose/pki
k create secret generic mini-switch-env --from-env-file=deploy/compose/.env \
  --from-env-file="$pki/keycloak/wallet-client.env" >/dev/null
# Material mTLS por identidad (las claves de las CA, nunca: pki/ca no se sube)
n=0
for dir in "$pki"/*/; do
  id=$(basename "$dir")
  [[ "$id" == ca || "$id" == crl ]] && continue
  files=()
  for f in "$dir"*; do [[ -f "$f" && "$f" != *.env ]] && files+=(--from-file="$f"); done
  k create secret generic "pki-$id" "${files[@]}" >/dev/null
  n=$((n + 1))
  if [[ -d "$dir/db" ]]; then
    for role in "$dir"db/*/; do
      r=$(basename "$role")
      k create secret generic "pki-$id-db-${r//_/-}" --from-file="$role/cert.pem" --from-file="$role/key.pem" \
        --from-file="$role/key.pk8" >/dev/null 2>&1 \
        || k create secret generic "pki-$id-db-${r//_/-}" --from-file="$role/cert.pem" --from-file="$role/key.pem" \
          --from-literal=key.pk8= >/dev/null
    done
  fi
done
k create secret generic pki-crl --from-file="$pki/crl/crl.pem" >/dev/null
echo "secretos: mini-switch-env y el material de $n identidades"

# Configuracion: los mismos directorios que monta el Compose
for c in postgres kafka valkey keycloak; do
  k create configmap "cfg-$c" --from-file="deploy/compose/$c/" >/dev/null
done

start=$(date +%s)
if ! helm install mini-switch deploy/helm/mini-switch -n "$ns" --wait --wait-for-jobs --timeout 25m \
  >"$work/helm.log" 2>&1; then
  echo "helm install no quedo listo:"; tail -5 "$work/helm.log"
  k get pods -o wide | sed 's/^/    /'
  for p in $(k get pods --no-headers | awk '$2 !~ /^1\/1/ && $3 != "Completed" {print $1}'); do
    echo "--- $p"; k logs "$p" --tail=20 2>&1 | sed 's/^/    /'
  done
  exit 1
fi
echo "helm install: $(k get pods --no-headers | grep -c Running) pods listos, kafka-init completo ($(( $(date +%s) - start )) s)"

# La toolbox de la demo: curl con el material de las terminales y de ops, en sus redes (edge/public/recon). No es del
# chart: es una herramienta de esta prueba. Cumple "restricted" como todo el namespace.
k apply -f - >/dev/null <<'YAML'
apiVersion: v1
kind: Pod
metadata:
  name: toolbox
  labels: { app.kubernetes.io/part-of: mini-switch, net.mini-switch.dev/public: "true", net.mini-switch.dev/app: "true", net.mini-switch.dev/recon: "true" }
spec:
  automountServiceAccountToken: false
  securityContext: { runAsNonRoot: true, runAsUser: 100, runAsGroup: 101, fsGroup: 101, seccompProfile: { type: RuntimeDefault } }
  containers:
    - name: curl
      image: curlimages/curl:8.11.1
      imagePullPolicy: IfNotPresent
      command: ["sleep", "3600"]
      securityContext: { allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: { drop: ["ALL"] } }
      volumeMounts: [{ name: pki, mountPath: /pki, readOnly: true }]
  volumes:
    - name: pki
      projected:
        defaultMode: 0440
        sources:
          - secret: { name: pki-ATM00001, items: [{ key: cert.pem, path: ATM00001/cert.pem }, { key: key.pem, path: ATM00001/key.pem }] }
          - secret: { name: pki-ATM00002, items: [{ key: cert.pem, path: ATM00002/cert.pem }, { key: key.pem, path: ATM00002/key.pem }] }
          - secret: { name: pki-ops, items: [{ key: cert.pem, path: ops/cert.pem }, { key: key.pem, path: ops/key.pem }, { key: ca.pem, path: ops/ca.pem }] }
YAML
k wait --for=condition=Ready pod/toolbox --timeout=120s >/dev/null

# Los puertos del Compose en 127.0.0.1 (los usan el simulador, el provisionador y la wallet)
for m in acquirer-gateway:8583:8583 token-vault:18091:8091 postgres-issuer:15432:5432 postgres-qr:15433:5432 \
  keycloak:8443:8443 qr-service:8092:8092 clearing-recon:8093:8093; do
  IFS=: read -r svc local remote <<<"$m"
  kubectl -n "$ns" port-forward "svc/$svc" "$local:$remote" >"$work/pf-$svc.log" 2>&1 &
  pf_pids+=($!)
done
sleep 5

if ! DEMO_SIN_BUILD=1 DEMO_K8S=1 bash scripts/demo.sh >"$work/demo.log" 2>&1; then
  echo "la demo fallo:"; tail -20 "$work/demo.log"; exit 1
fi
approved=$(grep -c "rc=00" "$work/demo.log" || true)
if [[ "$approved" -lt 3 ]] || ! grep -q "dispensado -> DISPENSED" "$work/demo.log" \
  || ! grep -q "cadena valida=true" "$work/demo.log"; then
  echo "la demo no dio lo esperado:"; tail -20 "$work/demo.log"; exit 1
fi
echo "demo: $approved retiros aprobados por mTLS, QR dispensada, clearing con la cadena valida"

# NetworkPolicy por la negativa (B8): un pod con las redes de qr-service (app, public, qr) llega a postgres-qr y NO a
# postgres-vault (red cde). Si la politica no se aplicara, los dos responderian.
probe() {   # probe <host> <puerto>: 0 si conecta
  k run "np-$RANDOM" --rm -i --restart=Never --quiet --image=curlimages/curl:8.11.1 --image-pull-policy=IfNotPresent \
    --labels="app.kubernetes.io/part-of=mini-switch,net.mini-switch.dev/app=true,net.mini-switch.dev/public=true,net.mini-switch.dev/qr=true" \
    --overrides='{"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"np","image":"curlimages/curl:8.11.1","command":["sh","-c","nc -z -w 5 '"$1"' '"$2"'"],"securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}}}]}}' \
    >/dev/null 2>&1
}
probe postgres-qr 5432 || { echo "NetworkPolicy: postgres-qr no responde desde la red qr (deberia)"; exit 1; }
if probe postgres-vault 5432; then
  echo "NetworkPolicy NO aplicada: desde las redes de qr-service se llega a la base del vault"; exit 1
fi
echo "NetworkPolicy: desde las redes de qr-service, postgres-qr responde y postgres-vault (CDE) no"
echo "K8S OK"

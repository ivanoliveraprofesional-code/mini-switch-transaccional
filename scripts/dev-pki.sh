#!/usr/bin/env bash
# PKI local para mTLS (ADR 0018) — SOLO DESARROLLO. Genera en deploy/compose/pki/ (en .gitignore, nunca se commitea):
#   ca/services-ca.{crt,key}, ca/terminals-ca.{crt,key}   dos CA separadas (ECDSA P-256)
#   <identidad>/{cert,key,ca,terminal-ca}.pem             un directorio por servicio o terminal; cada contenedor monta
#                                                          SOLO el suyo, asi nadie puede leer la clave de otro.
#   <servicio>/db/<rol>/{cert,key}.pem                     certificado de base de datos por rol (etapa 3): CN == rol
#                                                          (Postgres: clientcert=verify-full), SAN = svc/<servicio>
#   crl/crl.pem                                            CRL de las dos CA (lo montan todos los que verifican clientes)
#   wallet-app/{key,cert}.pem, keycloak/wallet-client.env  la app de la wallet de prueba (ADR 0019): su clave firma las
#                                                          aserciones private_key_jwt; Keycloak la conoce por el cert
# Identidad en el SAN URI: spiffe://mini-switch.local/svc/<servicio> o .../terminal/<id>. Vigencia corta (servicios
# 30 dias, terminales 90) y reemision automatica si al certificado le quedan menos de 7 dias. Las CA no se regeneran
# si existen (regenerarlas invalida todos los certificados emitidos). El CRL se re-firma en cada corrida (vale 7 dias)
# y conserva las revocaciones (scripts/revoke-terminal.sh). En AWS esto lo hace ACM Private CA (M6).
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash en Windows: que no convierta "/CN=..." en una ruta
cd "$(dirname "$0")/.."
out=deploy/compose/pki
domain=mini-switch.local
services=(token-vault issuer-authorizer switch-router acquirer-gateway qr-service clearing-recon demo-provisioner ops
  kafka kafka-admin postgres-issuer postgres-vault postgres-qr postgres-recon postgres-router postgres-keycloak keycloak valkey)
terminals=(ATM00001 ATM00002)
# Terminales de la carga (spec M4): CARGA_TERMINALES=n agrega CARGA001..CARGAnnn (tools/load-generator, LoadCards).
for ((n = 1; n <= ${CARGA_TERMINALES:-0}; n++)); do terminals+=("$(printf 'CARGA%03d' "$n")"); done
# Una terminal por escenario de caos (spec M4): CAOS0001..CAOS0007 (tools/chaos-runner).
for n in 1 2 3 4 5 6 7; do terminals+=("CAOS000$n"); done
# Roles de base de cada servicio (los mismos nombres que crean los scripts de deploy/compose/postgres y el Compose).
declare -A db_roles=(
  [issuer-authorizer]="issuer_app issuer_owner"
  [clearing-recon]="recon_ro recon_app recon_owner"
  [token-vault]="vault_owner"
  [switch-router]="router_app router_owner"
  [qr-service]="qr_app qr_owner"
  [demo-provisioner]="issuer_owner qr_owner"
  [keycloak]="keycloak_owner"
)
umask 077
mkdir -p "$out/ca" "$out/crl"

new_key() { openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$1" 2>/dev/null; }

ca() {
  local name=$1 cn=$2
  [[ -f "$out/ca/$name.crt" ]] && return
  new_key "$out/ca/$name.key"
  openssl req -x509 -new -key "$out/ca/$name.key" -sha256 -days 365 -subj "/CN=$cn" \
    -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -out "$out/ca/$name.crt"
  echo "CA nueva: $name"
}

# leaf <dir> <ca> <spiffe-path> <dias> <cn> <dns...>
leaf() {
  local dir=$out/$1 ca=$2 spiffe=$3 days=$4 cn=$5; shift 5
  mkdir -p "$dir"
  if [[ -f "$dir/cert.pem" ]] && openssl x509 -checkend $((7 * 86400)) -noout -in "$dir/cert.pem" >/dev/null; then
    # Vigente y con todos los nombres pedidos: se conserva. Si falta un nombre (p. ej. el alias -caos), se reemite.
    local sans d falta=0
    sans=$(openssl x509 -noout -ext subjectAltName -in "$dir/cert.pem" 2>/dev/null)
    for d in "$@"; do [[ "$sans" == *"DNS:$d"* ]] || falta=1; done
    [[ $falta -eq 1 ]] || return 0
  fi
  local san="URI:spiffe://$domain/$spiffe,IP:127.0.0.1"
  for d in "$@"; do san="$san,DNS:$d"; done
  new_key "$dir/key.pem"
  openssl req -new -key "$dir/key.pem" -subj "/CN=$cn" -out "$dir/req.csr"
  # Archivo y no <(...): el openssl nativo de Windows no puede abrir /dev/fd.
  printf '%s\n' "subjectAltName=$san" "basicConstraints=critical,CA:FALSE" "keyUsage=critical,digitalSignature" \
    "extendedKeyUsage=serverAuth,clientAuth" > "$dir/ext.cnf"
  openssl x509 -req -in "$dir/req.csr" -CA "$out/ca/$ca.crt" -CAkey "$out/ca/$ca.key" -CAcreateserial -sha256 \
    -days "$days" -out "$dir/cert.pem" -extfile "$dir/ext.cnf" 2>/dev/null
  rm -f "$dir/req.csr" "$dir/ext.cnf"
  cat "$dir/key.pem" "$dir/cert.pem" > "$dir/bundle.pem"   # Kafka (keystore PEM): clave + cadena en un archivo
  # pgjdbc sin PemSslSocketFactory (Keycloak) lee la clave del cliente en PKCS#8 DER
  openssl pkcs8 -topk8 -nocrypt -outform DER -in "$dir/key.pem" -out "$dir/key.pk8"
  chmod 0644 "$dir/key.pk8"
  cp "$out/ca/services-ca.crt" "$dir/ca.pem"
  cp "$out/ca/terminals-ca.crt" "$dir/terminal-ca.pem"
  # Los contenedores corren como nonroot (65532): el material se monta de solo lectura.
  chmod 0644 "$dir"/*.pem
  echo "certificado: $spiffe CN=$cn ($days dias)"
}

# Base de datos de revocaciones de una CA (formato de 'openssl ca'). Se conserva entre corridas.
ca_db() {
  local name=$1
  touch "$out/ca/$name.index"
  [[ -f "$out/ca/$name.crlnumber" ]] || echo 1000 > "$out/ca/$name.crlnumber"
  cat > "$out/ca/$name.cnf" <<EOF
[ ca ]
default_ca = switch
[ switch ]
database = $out/ca/$name.index
crlnumber = $out/ca/$name.crlnumber
default_md = sha256
default_crl_days = 7
unique_subject = no
EOF
}

# crl: re-firma el CRL de las dos CA y lo publica de forma atomica (los servicios lo recargan sin reiniciar).
crl() {
  local tmp="$out/crl/crl.pem.tmp" name
  : > "$tmp"
  for name in services-ca terminals-ca; do
    ca_db "$name"
    openssl ca -gencrl -config "$out/ca/$name.cnf" -keyfile "$out/ca/$name.key" -cert "$out/ca/$name.crt" \
      -out "$out/crl/$name.crl" 2>/dev/null
    cat "$out/crl/$name.crl" >> "$tmp"
  done
  chmod 0644 "$tmp"
  mv -f "$tmp" "$out/crl/crl.pem"
}

if [[ "${1:-}" == "--crl-only" ]]; then
  crl
  exit 0
fi

ca services-ca "mini-switch services CA (dev)"
ca terminals-ca "mini-switch terminals CA (dev)"
# <servicio>-caos: el alias del Toxiproxy en el Compose de caos (deploy/compose/caos.yaml, spec M4). Solo desarrollo.
for s in "${services[@]}"; do leaf "$s" services-ca "svc/$s" 30 "$s" "$s" "$s-caos" localhost; done
for t in "${terminals[@]}"; do leaf "$t" terminals-ca "terminal/$t" 90 "$t" localhost; done
for s in "${!db_roles[@]}"; do
  for role in ${db_roles[$s]}; do leaf "$s/db/$role" services-ca "svc/$s" 30 "$role" localhost; done
done
# Cliente OAuth de la wallet (ADR 0019): private_key_jwt con una clave propia; el certificado es autofirmado (no lo emite
# ninguna CA del switch: solo transporta la clave publica que el realm usa para verificar). Keycloak lo recibe por
# WALLET_CLIENT_CERT (DER en base64) desde keycloak/wallet-client.env.
if [[ ! -f "$out/wallet-app/cert.pem" ]]; then
  mkdir -p "$out/wallet-app"
  new_key "$out/wallet-app/key.pem"
  openssl req -x509 -new -key "$out/wallet-app/key.pem" -sha256 -days 365 -subj "/CN=wallet-app"     -out "$out/wallet-app/cert.pem"
  chmod 0644 "$out/wallet-app"/*.pem
  echo "cliente OAuth: wallet-app"
fi
echo "WALLET_CLIENT_CERT=$(grep -v -- ----- "$out/wallet-app/cert.pem" | tr -d '\r\n')" > "$out/keycloak/wallet-client.env"
chmod 0644 "$out/keycloak/wallet-client.env"
crl
echo "$out listo. Las claves de las CA quedan en $out/ca (solo para emitir; ningun contenedor las monta)."

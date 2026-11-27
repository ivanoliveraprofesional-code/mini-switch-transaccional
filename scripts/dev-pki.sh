#!/usr/bin/env bash
# PKI local para mTLS (ADR 0018) — SOLO DESARROLLO. Genera en deploy/compose/pki/ (en .gitignore, nunca se commitea):
#   ca/services-ca.{crt,key}, ca/terminals-ca.{crt,key}   dos CA separadas (ECDSA P-256)
#   <identidad>/{cert,key,ca,terminal-ca}.pem             un directorio por servicio o terminal; cada contenedor monta
#                                                          SOLO el suyo, asi nadie puede leer la clave de otro.
# Identidad en el SAN URI: spiffe://mini-switch.local/svc/<servicio> o .../terminal/<id>. Vigencia corta (servicios
# 30 dias, terminales 90) y reemision automatica si al certificado le quedan menos de 7 dias. Las CA no se regeneran
# si existen (regenerarlas invalida todos los certificados emitidos). En AWS esto lo hace ACM Private CA (M6).
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash en Windows: que no convierta "/CN=..." en una ruta
cd "$(dirname "$0")/.."
out=deploy/compose/pki
domain=mini-switch.local
services=(token-vault issuer-authorizer switch-router acquirer-gateway qr-service clearing-recon demo-provisioner ops
  kafka kafka-admin postgres-issuer postgres-vault postgres-qr postgres-recon postgres-router)
terminals=(ATM00001 ATM00002)
umask 077
mkdir -p "$out/ca"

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

# leaf <dir> <ca> <spiffe-path> <dias> <dns...>
leaf() {
  local dir=$out/$1 ca=$2 spiffe=$3 days=$4; shift 4
  mkdir -p "$dir"
  if [[ -f "$dir/cert.pem" ]] && openssl x509 -checkend $((7 * 86400)) -noout -in "$dir/cert.pem" >/dev/null; then
    return
  fi
  local san="URI:spiffe://$domain/$spiffe,IP:127.0.0.1"
  for d in "$@"; do san="$san,DNS:$d"; done
  new_key "$dir/key.pem"
  openssl req -new -key "$dir/key.pem" -subj "/CN=$1" -out "$dir/req.csr"
  # Archivo y no <(...): el openssl nativo de Windows no puede abrir /dev/fd.
  printf '%s\n' "subjectAltName=$san" "basicConstraints=critical,CA:FALSE" "keyUsage=critical,digitalSignature" \
    "extendedKeyUsage=serverAuth,clientAuth" > "$dir/ext.cnf"
  openssl x509 -req -in "$dir/req.csr" -CA "$out/ca/$ca.crt" -CAkey "$out/ca/$ca.key" -CAcreateserial -sha256 \
    -days "$days" -out "$dir/cert.pem" -extfile "$dir/ext.cnf" 2>/dev/null
  rm -f "$dir/req.csr" "$dir/ext.cnf"
  cat "$dir/key.pem" "$dir/cert.pem" > "$dir/bundle.pem"   # Kafka (keystore PEM): clave + cadena en un archivo
  cp "$out/ca/services-ca.crt" "$dir/ca.pem"
  cp "$out/ca/terminals-ca.crt" "$dir/terminal-ca.pem"
  # Los contenedores corren como nonroot (65532): el material se monta de solo lectura.
  chmod 0644 "$dir"/*.pem
  echo "certificado: $spiffe ($days dias)"
}

ca services-ca "mini-switch services CA (dev)"
ca terminals-ca "mini-switch terminals CA (dev)"
for s in "${services[@]}"; do leaf "$s" services-ca "svc/$s" 30 "$s" localhost; done
for t in "${terminals[@]}"; do leaf "$t" terminals-ca "terminal/$t" 90 localhost; done
echo "$out listo. Las claves de las CA quedan en $out/ca (solo para emitir; ningun contenedor las monta)."

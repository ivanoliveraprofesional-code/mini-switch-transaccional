#!/bin/sh
# El usuario ACL de qr-service con su contrasena (VALKEY_QR_PASSWORD): el archivo ACL no admite variables, se arma en
# /tmp (tmpfs). El usuario default queda deshabilitado. Solo los comandos que usa qr-service (incluidos los que corre
# el script del token bucket) y solo sus prefijos de claves.
set -eu
: "${VALKEY_QR_PASSWORD:?falta VALKEY_QR_PASSWORD}"
umask 077
cat > /tmp/users.acl <<ACL
user default off
user qr-service on >${VALKEY_QR_PASSWORD} ~rl:* ~dpop:* resetchannels -@all +evalsha +eval +script|load +hmget +hset +pexpire +time +set +ping +hello +auth +client|setinfo +client|setname
ACL
exec valkey-server /etc/mini-switch/valkey/valkey.conf --aclfile /tmp/users.acl

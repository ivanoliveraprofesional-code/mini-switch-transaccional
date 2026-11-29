# ADR 0035 — Adaptadores AWS (KMS, S3 Object Lock, ACM Private CA, ALB) y Terraform en aws-emulator

**Estado:** Aceptado (2026-11-29). Pedido humano: "hacé el a)" (los adaptadores de M6); Terraform y Helm los
escribe el agente ("tanto terraform como helm son tuyos"). El humano aceptó las decisiones de diseño ("acepto tus
decisiones de diseño"), incluidas la retención de 7 días como default de la variable (en AWS real se fija al
desplegar: COMPLIANCE no se acorta) y dejar `secrets.tf` fuera del escaneo de trivy hasta actualizarlo en otra tanda.
Spec: `docs/specs/M6-aws.md`.

## Contexto
El diseño (`arquitectura-punta-a-punta.md` §4, diagrama 4) pone la KEK del vault en KMS, el archivo de clearing en S3
con Object Lock, los certificados en ACM Private CA y la wallet detrás de un ALB. Hasta ahora el código solo tenía
los sustitutos locales (KEK AES en una variable, directorio, `dev-pki.sh`, conexión directa). El entorno es
**aws-emulator** (el emulador oficial de AWS, CC0), versión 1.0.826, en Docker.

## Decisión
1. **Un módulo `libs/switch-aws`** con `AwsClients`: región, endpoint y CA del endpoint configurables; con endpoint
   propio, path-style en S3 y sin inyección de prefijos de host. Cliente HTTP del JDK (`url-connection-client`): ni
   Apache ni Netty en las imágenes. En AWS alcanza con la región y la cadena de credenciales por defecto.
2. **KEK en KMS** (`KmsKeyEncryptionService`): `Encrypt`/`Decrypt` de la DEK por registro sobre el **alias** de la
   CMK con contexto de cifrado `purpose=token-vault-dek`; `kek_id = kms:<alias>`. Sin KMS la operación falla: **no hay
   fallback** a una clave local. Migración: `RoutingKeyEncryptionService` envuelve con KMS y desenvuelve cada registro
   con la KEK que lo envolvió. `Decrypt` en cada destokenización: sin caché de DEK en memoria (una DEK en claro
   cacheada es justo lo que la envelope encryption evita); el costo es un llamado a KMS por PIN verificado.
3. **Archivo de clearing en S3** (`S3FileSink`) con Object Lock **COMPLIANCE** por defecto del bucket, versionado,
   checksum SHA-256 y SSE-KMS con su propia CMK. Al arrancar verifica versionado + COMPLIANCE y si no, **no arranca**.
   Re-correr un día crea una versión nueva; la anterior queda retenida.
4. **Certificados de ACM Private CA** (`tools/aws-ops`, `scripts/aws-pki.sh`): dos CA raíz EC P-256 (servicios y
   terminales, como la PKI local), hojas con la plantilla `EndEntityCertificate_APIPassthrough/V1` (SAN URI SPIFFE +
   DNS + IP). **La clave se genera donde se usa**; a la CA solo va el CSR. Mismos archivos que `dev-pki.sh` y mismas
   identidades (`scripts/pki-identities.sh`): `switch-tls` no cambia. CRL en S3 (DER), bajado y concatenado en PEM.
5. **Detrás del ALB** (`TrustedProxyFilter` de qr-service, solo `/v1/wallets/**`): `X-Forwarded-For/Proto/Port`
   valen solo si la conexión viene de un CIDR de `qr.trusted-proxies` (vacío por defecto). La IP del cliente es la
   primera desde la derecha que no es un proxy de confianza; el `htu` del proof DPoP es la URL pública.
   `X-Forwarded-Host` se ignora (el ALB conserva `Host`). No se usa `server.forward-headers-strategy`: el
   `RemoteIpValve` de Tomcat confía por defecto en todas las redes privadas, y en el Compose cualquier contenedor lo es.
6. **Keycloak con Postgres** por TLS 1.3 `verify-full` + certificado con CN == rol (`postgres-keycloak`; RDS en AWS).
7. **Terraform** (`deploy/terraform`, provider aws 6.73.0, random 3.9.1): las dos CMK con política de clave de
   mínimo privilegio, los buckets (sin ACL ni acceso público), las CA, los roles de las tareas y los secretos. Los
   secretos salen de un recurso **efímero** y se escriben con `secret_string_wo`: no quedan ni en el plan ni en el
   estado. `scripts/aws.sh` (etapa `aws`): emulador limpio → apply → **plan sin cambios** → certificados → smoke S1-S4
   con los adaptadores de los servicios, **asumiendo el rol de cada tarea** → destroy.

## Hallazgos del emulador (1.0.826)
- **Evalúa las políticas de clave de KMS y las de IAM de los roles** (el diseño, §5, decía que no): los smoke tests
  prueban mínimo privilegio de verdad. Sin el rol del vault no se cifra; con el rol y otro contexto tampoco; el rol de
  la conciliación escribe pero no lee el archivo. El §5 del diseño se corrige.
- **S3 Control no llega** (el SDK antepone la cuenta al host). El provider ≥ 6.23 lee los tags de un bucket por S3
  Control: con `skip_credentials_validation` + `skip_requesting_account_id` (solo en el emulador) vuelve a
  `GetBucketTagging`.
- **El CRL no se publica con el ACL por defecto** (`PUBLIC_READ`) en un bucket `BucketOwnerEnforced`: hace falta
  `S3ObjectAcl = BUCKET_OWNER_FULL_CONTROL`. Pasa igual en AWS; queda en el módulo `private-ca`.
- Ni Terraform con `force_destroy` borra un bucket con versiones en COMPLIANCE: `aws.sh` lo verifica.

## Alternativas descartadas
- *Claves de las hojas generadas por Terraform* (`tls_private_key`): quedan en el estado.
- *`aws_acmpca_certificate` por hoja*: lo mismo, más 40 recursos que rotan cada 30 días en el estado.
- *Caché de DEK desenvueltas en el vault*: menos llamados a KMS a cambio de claves en claro en memoria.
- *GOVERNANCE en vez de COMPLIANCE*: un usuario con `s3:BypassGovernanceRetention` borra la evidencia.
- *`forward-headers-strategy=native`*: ver 5.

## Consecuencias
- Dos módulos nuevos (`libs/switch-aws`, `tools/aws-ops`) y una etapa del pipeline (`aws`, ~2 min, 2 GB).
- El vault con KMS hace un llamado de red más por tokenización y por verificación de PIN (WarmUp `kms`).
- `trivy` 0.59.1 no entiende los bloques `ephemeral` de `secrets.tf` (lo saltea con un error en el log): ese archivo
  no pasa por el escaneo de IaC hasta actualizar trivy.
- M6b (otra tanda): ECS, RDS, MSK, ElastiCache, ALB/NLB y Cloud Map en el mismo Terraform, y los charts de Helm.

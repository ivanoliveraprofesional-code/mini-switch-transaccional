# M6 — Adaptadores AWS y Terraform en aws-emulator

> Estado: **implementada y aceptada** (2026-11-29: "acepto tus decisiones de diseño"). A1-A11 con tests. Pedido humano: "hacé el a)", y el Terraform
> también lo escribe el agente (antes lo armaba el humano). El pentest y Renovate/Dependabot quedan fuera de esta
> tanda. Diseño: `arquitectura-punta-a-punta.md` §3, §5 y §11; ADR 0035.

## Problema
El switch corre en Compose con sustitutos locales de los servicios administrados: la KEK del vault es una clave
AES local, el archivo de clearing va a un directorio, los certificados salen de `scripts/dev-pki.sh` y la wallet le
habla a qr-service sin balanceador. El diseño objetivo (diagrama 4, "Despliegue AWS") los reemplaza por KMS, S3 con
Object Lock, ACM Private CA y un ALB. Hasta ahora no había código para ninguno.

## Emulador
- **aws-emulator 1.0.826** (el emulador oficial de AWS, CC0), en Docker: `deploy/aws-emulator/Dockerfile` instala
  el RPM oficial sobre `amazonlinux:2023-minimal` y **apaga la telemetría** (`EMULATOR_TELEMETRY=off`).
- Spike (2026-11-29), todo OK sobre el emulador:

  | Servicio | Probado |
  |---|---|
  | KMS | CMK con rotación, alias, `GenerateDataKey`/`Encrypt`/`Decrypt`; un contexto de cifrado distinto se rechaza (`InvalidCiphertextException`) |
  | S3 | bucket con Object Lock COMPLIANCE 7 días por defecto; borrar una versión se rechaza (`AccessDenied`) aun con `BypassGovernanceRetention`; `If-None-Match: *` da `PreconditionFailed` |
  | ACM Private CA | raíz EC P-256 instalada; hoja con SAN URI SPIFFE + DNS (`EndEntityCertificate_APIPassthrough/V1`), EKU servidor y cliente, firmada por la raíz; revocación |
  | Secrets Manager | `PutSecretValue`/`GetSecretValue` |

- **S3 Control no llega al emulador** (el SDK siempre antepone la cuenta al host: `000000000000.127.0.0.1`). El
  provider de Terraform ≥ 6.23 lee los tags de un bucket por S3 Control; con `skip_credentials_validation` y
  `skip_requesting_account_id` el provider no conoce la cuenta y vuelve a `GetBucketTagging`. Solo en el emulador.

## Alcance
1. **KMS para la KEK del vault.** `KmsKeyEncryptionService`: cada DEK se envuelve con `Encrypt` sobre el alias de
   la CMK y contexto de cifrado `{"purpose":"token-vault-dek"}`; se desenvuelve con `Decrypt` y el mismo contexto. La
   KEK nunca sale de KMS. El `kek_id` del registro es `kms:<alias>`. Los registros con la KEK local siguen
   desenvolviéndose si esa clave está configurada (migración: lo nuevo se envuelve con KMS).
2. **S3 con Object Lock para el archivo de clearing.** `S3FileSink`: `PutObject` con checksum SHA-256 bajo
   `clearing/<nombre>`; la retención la pone el default del bucket (COMPLIANCE). Al arrancar verifica que el bucket
   tenga Object Lock COMPLIANCE y versionado: si no, **no arranca** (falla cerrado). Re-correr un día escribe una
   versión nueva; la anterior queda retenida.
3. **Certificados de ACM Private CA.** `scripts/aws-pki.sh` emite, con las dos CA privadas (servicios y terminales),
   los mismos archivos que `dev-pki.sh` (`<identidad>/{cert,key,ca,terminal-ca}.pem`, CRL). La clave privada se genera
   en local; a la CA solo viaja el CSR. Las identidades SPIFFE no cambian, así que `switch-tls` no cambia.
4. **Detrás del ALB (qr-service).** `X-Forwarded-For`/`X-Forwarded-Proto`/`X-Forwarded-Port` solo valen si la
   conexión viene de un proxy de confianza (`qr.trusted-proxies`, CIDR; vacío = ninguno, el default). Con eso la IP
   del rate limiting es la del cliente y el `htu` del proof DPoP es la URL pública.
5. **Keycloak con Postgres** en vez de la base embebida (lo dejó pendiente la spec de la wallet).
6. **Terraform** (`deploy/terraform`) de lo que usan los puntos 1-3: CMK + alias, bucket con Object Lock, las dos CA,
   secretos. `scripts/aws.sh`: emulador → `terraform apply` → smoke tests → `terraform destroy`; etapa `aws` del
   pipeline.

Después, en otra tanda (M6b): el resto del diagrama 4 en Terraform (ECS, RDS, MSK, ElastiCache, ALB/NLB, Cloud Map).

## Fuera de alcance
Pentest, write-up, Renovate/Dependabot (decisión del humano), AWS real. Helm va con M6b. Como dice el diseño (§5), IAM y los
security groups se declaran pero no se presentan como controles: el emulador no los evalúa.

## Criterios de aceptación
- **A1** El vault con KMS tokeniza y destokeniza; el `kek_id` guardado es `kms:<alias>`; el DEK en la base no es el
  DEK en claro y cambiar el contexto de cifrado hace fallar el descifrado.
- **A2** Un registro envuelto con la KEK local se sigue destokenizando con KMS como KEK primaria; uno nuevo usa KMS.
- **A3** Con KMS caído el vault falla la operación sin guardar nada (no hay fallback a una clave local).
- **A4** El archivo de clearing en S3 queda con retención COMPLIANCE; no se puede borrar su versión; su checksum
  SHA-256 es el de la corrida.
- **A5** Re-correr el día deja dos versiones retenidas.
- **A6** Sin Object Lock COMPLIANCE en el bucket, clearing-recon no arranca.
- **A7** Un certificado emitido por la CA privada tiene la identidad SPIFFE pedida y `switch-tls` lo acepta; uno
  revocado aparece en el CRL.
- **A8** Sin proxy de confianza, `X-Forwarded-For` se ignora (rate limiting por la IP de la conexión) y un proof
  DPoP con el `htu` público se rechaza.
- **A9** Desde un proxy de confianza, la IP es la del `X-Forwarded-For` y el `htu` público vale.
- **A10** Keycloak arranca con Postgres (TLS `verify-full`) y el realm de la wallet funciona igual (K1-K6).
- **A11** `scripts/aws.sh` aplica el Terraform en el emulador, pasa los smoke tests y destruye todo.

# Mini Switch Transaccional — Arquitectura punta a punta

> Documento de justificación: **qué** se construye, **dónde** corre, **cómo se protege** y **por qué**.
> Complementa a `proyecto-mini-switch-transaccional.md` (diseño funcional) y a
> [`docs/diagramas/proyecto-mini-switch-transaccional.drawio`](docs/diagramas/proyecto-mini-switch-transaccional.drawio) (pestañas 1 a 5: la 4 es el despliegue y la 5 la seguridad).
> Cada decisión se convierte en un ADR en `docs/adr/`.

---

## 0. Alcance

- Proyecto de portfolio diseñado con criterios de producción. **Todo corre en local**: no hay despliegue en AWS real.
- Datos de prueba: PAN de rangos de test y claves generadas para el proyecto.
- Dos entornos locales con roles distintos:
  - **aws-emulator:** infraestructura como código (Terraform) e integraciones con servicios AWS.
  - **Docker Compose:** runtime donde se prueba **la seguridad en serio** (segmentación, mTLS, permisos), la carga y el
    chaos.
- **Regla:** lo que el emulador no soporta queda fuera del diseño. No se agregan controles que no se puedan ejecutar y
  probar en local.
- Las cifras de fidelidad son de **aws-emulator v1.0.607 (24/11/2026)**, agregadas desde su `scores.json`
  (tests aprobados sobre totales por servicio). Se re-verifican en el spike de M0.

---

## 1. Drivers de arquitectura

En orden de prioridad. Cuando dos chocan, gana el de arriba.

| # | Atributo | Qué significa acá | Cómo se demuestra |
|---|---|---|---|
| 1 | **Corrección del dinero** | Nunca se crea ni se pierde dinero; ningún mensaje genera dos efectos | Teoremas en Lean + tests basados en modelo + conciliación |
| 2 | **Seguridad** | Datos de tarjeta, claves y ledger protegidos; mínimo privilegio; todo auditado | Sección 7; pruebas estáticas, dinámicas y pentest en local |
| 3 | **Auditabilidad** | Todo cambio es trazable y no se puede alterar sin que se note | Cadena de hash + anclas externas + pgaudit |
| 4 | **Disponibilidad de la autorización** | Si el emisor cae, la red sigue autorizando con límites | STIP + timeouts escalonados + chaos tests |
| 5 | **Latencia** | p99 < 300 ms en autorización a 500 TPS | k6/Gatling en Compose |
| 6 | **Operabilidad** | Se puede seguir una transacción de punta a punta | OpenTelemetry con el RRN |
| 7 | **Costo** | Cero: todo en una PC | aws-emulator + Compose |

Restricciones: Windows + Docker Desktop (WSL2), una persona más agentes, y solo estándares públicos
(ISO 8583, ISO 9564, ANSI X9.24, EMVCo QR, PCI DSS v4.0.1). Nada de código ni de specs de ningún empleador.

---

## 2. Vista lógica

```
Terminal ATM/POS ─(red de terminales, mTLS)─ ISO 8583 ─▶ acquirer-gateway ──▶ token-vault (CDE)
                                                           │  Kafka
                                                           ▼
                                                      switch-router ──gRPC/mTLS──▶ issuer-authorizer ──▶ PostgreSQL (ledger)
Wallet QR ─(red pública, OAuth/FAPI)─ REST ──▶ qr-service ───────────────────────▶ issuer-authorizer          │ outbox
                                                                                                             ▼
                                                    clearing-recon ◀── event store (Kafka) ◀─────────────────┘
```

**`token-vault`:** servicio propio, con su propia base, dentro del entorno de datos de tarjeta (CDE). Es el **único**
lugar donde existe el PAN, y está cifrado. Ver 7.3.

---

## 3. Decisiones de arquitectura y sus porqués

### 3.1 Java 21 + Spring Boot + jPOS
El público objetivo (bancos, procesadores, switches) es mayoritariamente Java, y jPOS es el estándar de facto para
ISO 8583. Con virtual threads alcanza un hilo por conexión TCP. Descartados: Rust y Go, que no aportan al objetivo y
obligan a reimplementar ISO 8583. El lenguaje que define la corrección es **Lean** (3.10).

### 3.2 Ledger en PostgreSQL, doble entrada, inmutable
ACID, constraints y aislamiento serializable donde hay write skew (límites diarios). El saldo es una proyección de los
asientos. Descartados: DynamoDB y event sourcing puro.

### 3.3 Ledger encadenado por hash, con anclas externas (no blockchain)
- Cada journal tiene `seq`, `prev_hash` y `entry_hash = SHA-256(prev_hash ‖ journal canónico)`. Hay un trigger y
  permisos que bloquean `UPDATE`/`DELETE` (7.5).
- **Ancla diaria** del hash de cabeza, fuera de la base:
  1. en el **archivo de clearing** entregado a la contraparte;
  2. en un **vault de AWS Backup con Vault Lock** (probado en el emulador: aplica la retención mínima y el legal hold
     bloquea borrados);
  3. en **S3 con Object Lock**, **solo si** el spike confirma que el emulador bloquea el borrado; si no, se descarta.
- No blockchain: hay un operador central confiable, el consenso agrega latencia y los datos de tarjeta no pueden ir a
  un registro replicado.
- Trade-off: una cadena global serializa la escritura en la cabeza. Se mide a 500 TPS; si es un cuello de botella, se
  particiona por shard y se ancla una raíz Merkle.

### 3.4 Kafka (MSK) particionado por account id + outbox
Orden por cuenta y paralelismo entre cuentas. El outbox elimina el dual-write.

### 3.5 Idempotencia por clave natural ISO 8583
`(terminal_id, stan, fecha_local, mti_base)` + RRN, con unique constraint. Se guarda la respuesta original y se
reenvía ante duplicados.

### 3.6 Timeouts escalonados, y solo el gateway origina reversos
terminal > gateway > router > issuer. Store-and-forward hasta el 0430.

### 3.7 Stand-in processing (STIP)
Autorización con límites reducidos si el emisor cae, más advices 0120. Los límites de STIP son también un control de
riesgo (7.9).

### 3.8 Tokenización con `token-vault` dedicado (ver 7.3)

### 3.9 Redis solo para estado no crítico
Sesiones QR y rate limiting. El consumo del token QR se decide en Postgres (compare-and-set).

### 3.10 Verificación formal con Lean 4
Modelo ejecutable del núcleo con **7 teoremas**. El séptimo es de seguridad: un mensaje con MAC inválido no produce
ningún efecto. El Java se contrasta contra el modelo con jqwik.

### 3.11 ECS Fargate en lugar de EKS
Menos piezas, menos superficie de ataque y mejor fidelidad en el emulador (77 %, corre contenedores reales).

### 3.12 NLB para ISO 8583, ALB para REST
ISO 8583 es TCP persistente con length-prefix y necesita un balanceador de capa 4. El wallet usa HTTPS sobre ALB.
El rate limiting del wallet se hace en la aplicación (Redis), no en un WAF.

### 3.13 Payment Cryptography detrás de interfaces; hsm-mock para la traducción de PIN
`PinTranslator`, `MacService` y `KeyManager` son interfaces. MAC y generación y verificación de PIN usan Payment
Cryptography en el emulador. `TranslatePinData` con formatos ISO no funciona en el emulador, así que la traducción
ISO 9564 formato 0 la hace hsm-mock, que es un componente local propio.

### 3.14 Terraform en lugar de CloudFormation/CDK
CloudFormation aprueba solo ~30 % de sus tests en el emulador (1382 de 4546). El provider de Terraform toma el
endpoint del emulador desde variables de entorno.

### 3.15 Una región, una cuenta, VPC de tres capas
Es lo que soporta el emulador. Lo multi-AZ, multi-región y multi-cuenta queda fuera.

### 3.16 La seguridad se prueba en Compose
El emulador acepta la configuración de IAM y security groups, pero no la aplica. Docker sí aplica la separación entre
redes, Postgres aplica sus permisos y el TLS mutuo lo aplican los propios servicios. Por eso:
- **el emulador** demuestra que la infraestructura se despliega y que las integraciones con AWS funcionan;
- **Compose** es el entorno donde los controles de seguridad se ejecutan de verdad y donde se ataca (7.12).

---

## 4. Mapeo a AWS (en el emulador)

| Componente | Servicio | Configuración clave |
|---|---|---|
| Servicios Java | ECS Fargate | 1 servicio por componente, 2 tareas, contenedor endurecido (7.7) |
| Imágenes | ECR | Tags inmutables; despliegue por digest |
| Entrada ISO 8583 | NLB TCP :8583 | mTLS terminado en el gateway |
| Entrada wallet | ALB HTTPS :443 | Certificado de ACM Private CA |
| Ledger y estado | RDS PostgreSQL | KMS, TLS obligatorio, un usuario por servicio |
| Bóveda de tokens | RDS PostgreSQL dedicado (CDE) | PAN cifrado; solo token-vault conecta |
| Mensajería | MSK | TLS en tránsito, KMS |
| Caché | ElastiCache Redis | TLS + AUTH, sin datos de tarjeta |
| Criptografía de pagos | Payment Cryptography (+ hsm-mock para traducir PIN) | Jerarquía de claves (7.4) |
| Claves | KMS | CMK por dominio |
| Secretos | Secrets Manager | Inyectados por referencia en la task definition |
| PKI interna | ACM Private CA | Certificados mTLS de servicios y terminales |
| Discovery | Cloud Map | Router → issuer por nombre |
| Logs y métricas | CloudWatch Logs / CloudWatch | KMS, filtro de PAN antes de emitir |
| Trazas | X-Ray (ADOT) | RRN como atributo |
| Ancla del ledger | AWS Backup + Vault Lock (S3 Object Lock si el spike lo confirma) | Retención mínima |
| Jobs | ECS scheduled task (EventBridge) | clearing-recon diario |

---

## 5. Fidelidad del aws-emulator

Solo los servicios que se usan. Tests aprobados sobre totales en v1.0.607:

| Servicio | Aprobados | Observación |
|---|---|---|
| ECS | 778/1012 (77 %) | run-task real, health checks, ciclo de vida: OK |
| RDS | 619/815 (76 %) | Sesiones Postgres reales con TLS: OK; usar el puerto por defecto |
| MSK | 221/289 (76 %) | produce/fetch en VPC: OK; topics creados por Terraform o por la app |
| ElastiCache | 179/229 (78 %) | SET/GET/TTL: OK |
| ELBv2 | 630/765 (82 %) | ALB OK; NLB TCP parcial → si falla, el simulador va directo al gateway por Cloud Map |
| Payment Cryptography | 57/61 | MAC y PIN PVV OK; traducción de PIN ISO → hsm-mock |
| KMS / Secrets Manager | 92 % / 91 % | OK |
| ACM Private CA | 137/142 (96 %) | OK |
| AWS Backup | 159/221 (72 %) | Vault Lock y legal hold: OK |
| S3 | 2616/2988 (88 %) | Path-style obligatorio; Object Lock a confirmar en el spike |
| CloudWatch / Logs / X-Ray | 90 % / 85 % / 90 % | OK |
| Cloud Map | 114/119 (96 %) | Requiere `AWS_DISABLE_HOST_PREFIX_INJECTION=true` |

**Corrección (v1.0.826, M6, ADR 0035):** el emulador **sí evalúa** las políticas de clave de KMS y las de IAM de los
roles: los smoke tests de `scripts/aws.sh` prueban mínimo privilegio (sin el rol del vault no se cifra; con otro
contexto de cifrado tampoco; el rol de la conciliación escribe el archivo pero no lo lee). Los bucket policies y el
resto de lo que sigue no se probaron.

**Fuera del diseño por no estar soportado:** bloqueo por security groups, NACLs,
WAF, CloudFront, Shield, GuardDuty, Security Hub, Config, Inspector, CloudTrail como control, CloudFormation,
multi-AZ, multi-región y multi-cuenta.
Los roles IAM y los security groups se declaran igual en Terraform, porque ECS los necesita para funcionar, pero
**no se los presenta como controles de seguridad**.

---

## 6. Entornos

| Entorno | Para qué |
|---|---|
| **aws-emulator** | Terraform completo, integraciones AWS (KMS, Secrets, Payment Cryptography, RDS, MSK, ECS), smoke tests funcionales |
| **Docker Compose** | Desarrollo, **pruebas de seguridad**, pentest, carga (500 TPS) y chaos (Toxiproxy) |

Las mismas imágenes y la misma configuración por variables de entorno corren en los dos.

**Redes de Compose (la segmentación de seguridad real):**

| Red | Quién está | Quién **no** puede entrar |
|---|---|---|
| `net-terminals` | simuladores ATM/POS, gateway | todo lo demás |
| `net-public` | simulador wallet, qr-service | gateway, vault, bases |
| `net-cde` | gateway, token-vault, base del vault, hsm-mock | router, issuer, qr, clearing |
| `net-app` | gateway, router, issuer, qr-service, clearing, Kafka, Redis | terminales, wallet |
| `net-data` | issuer, clearing, Postgres del ledger | gateway, qr, router |
| `net-obs` | collector OTel, Prometheus, Grafana | sin acceso a las bases |

Las redes `net-cde` y `net-data` son `internal: true` (sin salida a internet).

---

## 7. Seguridad

### 7.1 Modelo de amenazas
`docs/threat-model.md` aplica STRIDE por cada frontera de confianza.

| Amenaza | Ejemplo | Controles (todos ejecutables en local) |
|---|---|---|
| Suplantación de terminal | Un dispositivo falso envía 0200 | mTLS con certificado por terminal + MAC con claves DUKPT + allowlist de terminales |
| Manipulación de mensajes | Cambiar el monto en tránsito | MAC ISO 9797; MAC inválido ⇒ sin efecto (teorema 7) |
| Replay | Reenviar un 0200 capturado | Idempotencia + ventana temporal + STAN; QR de un solo uso |
| Robo de PAN | Volcado de la base o de logs | PAN solo en token-vault, cifrado; logs filtrados; test que falla el build |
| Robo de PIN | Captura en memoria o en logs | Solo PIN blocks cifrados; traducción dentro del HSM o del mock |
| Robo de claves | Claves en variables de entorno o en código | Claves en KMS o Payment Cryptography, usadas por referencia |
| Manipulación del ledger | Un usuario de base modifica asientos | Sin `UPDATE`/`DELETE`, cadena de hash, anclas externas, pgaudit |
| Movimiento lateral | Un servicio comprometido llega a todo | Redes separadas en Compose, mTLS con allowlist de identidades, usuario de base por servicio |
| Abuso del wallet | Credential stuffing, flooding | OAuth 2.1 / FAPI 2.0, DPoP, rate limit en la aplicación |
| Denegación de servicio | Saturar conexiones TCP | Límite de conexiones por terminal en el gateway, backpressure |
| Cadena de suministro | Dependencia o imagen maliciosa | SBOM, Trivy, imágenes firmadas, digests fijados |
| Secretos filtrados | Credenciales en el repo | gitleaks, Secrets Manager, nada en variables planas |
| Repudio | "Yo no hice esa operación" | Logs de auditoría de aplicación, pgaudit, RRN de punta a punta |

### 7.2 Zonas de confianza y alcance PCI
- **CDE:** `acquirer-gateway`, `token-vault`, su base y la criptografía de pagos.
- **Fuera del CDE:** router, issuer, qr-service y clearing **solo ven tokens**.
- **Terminales:** red propia; solo llegan al gateway.
- **Wallet:** red pública; solo llega a qr-service.
- La separación la aplica Docker (sección 6) y se prueba con tests negativos de conectividad (7.12).

### 7.3 Datos de tarjeta (PCI DSS req. 3)
- **Token-vault:** recibe un PAN y devuelve un token que preserva el BIN para rutear y los últimos 4 dígitos. Guarda el
  PAN con envelope encryption (clave de datos en KMS).
- **Destokenizar** solo lo puede hacer el gateway: operación auditada y con rate limit.
- **Datos sensibles de autenticación** (track, CVV, PIN block) nunca se guardan después de autorizar (PCI 3.3).
- **Logs:** un filtro en el logger enmascara secuencias que pasan Luhn, y un test en CI busca PAN en todos los logs
  después de generar tráfico: si encuentra uno, el build falla.

### 7.4 Gestión de claves (ANSI X9.24, PCI PIN)
```
Raíz (Payment Cryptography / hsm-mock, nunca sale)
 ├── BDK (AES DUKPT) ──▶ clave única por transacción en cada terminal (PIN y MAC)
 ├── ZPK / ZAK ──▶ zona switch ↔ emisor (PIN y MAC)
 ├── Clave de datos del token-vault (PAN)
 └── Clave HMAC de tokens QR
KMS: cifrado en reposo de RDS, MSK, logs y secretos
```
- Las aplicaciones nunca ven una clave en claro: operan por ARN o alias.
- Rotación documentada en `docs/runbooks/key-rotation.md`.
- Control dual y conocimiento dividido para importar claves de zona: se documenta y se simula con dos custodios.

### 7.5 Base de datos
- **Un usuario por servicio:** `issuer_app` puede `SELECT`/`INSERT` en el ledger pero **no** `UPDATE`/`DELETE` ni DDL;
  `recon_ro` es solo lectura; `migrator` hace DDL y solo se usa desde el pipeline.
- TLS obligatorio (`sslmode=verify-full` en JDBC). Credenciales en Secrets Manager.
- **pgaudit** para DDL y accesos privilegiados.
- Todo esto lo aplica Postgres en sí, así que se prueba igual en el emulador y en Compose.

### 7.6 Comunicación entre servicios
- **mTLS en todo el tráfico interno** con certificados de ACM Private CA (en Compose, los certificados se montan
  como secretos).
- **Allowlist por identidad del certificado:** router → issuer sí; gateway → issuer no. Lo aplica cada servicio.
- **Kafka:** TLS con autenticación por certificado y ACLs por topic (el gateway solo produce en `auth.requests`, etc.).

### 7.7 Contenedores
- Imagen base mínima (JRE distroless), **usuario no-root**, sistema de archivos de solo lectura.
- `cap_drop: [ALL]`, `no-new-privileges`, sin modo privilegiado y sin shell en la imagen.
- Despliegue por digest y con imágenes firmadas (cosign con clave local).
- Límites de CPU y memoria y healthchecks por servicio.

### 7.8 API del wallet
- OAuth 2.1 / OIDC con **perfil FAPI 2.0**: PKCE, tokens cortos (5 min) **ligados al cliente con DPoP**. Proveedor de
  identidad local (Keycloak) en Compose.
- **QR** firmado con HMAC, atado a `wallet_id`, monto y terminal, con TTL de 120 s y un solo uso (teorema 4).
- Rate limit por IP y por usuario en la aplicación (Redis) y validación estricta de esquema.

### 7.9 Riesgo y fraude
Reglas de velocidad por tarjeta y por terminal, límites diarios con aislamiento serializable y límites de STIP más
bajos. Alertas ante picos de rechazos por PIN, MAC inválidos y reversos fuera de lo normal.

### 7.10 Cadena de suministro y pipeline (PCI DSS req. 6)
- **Repositorio:** `main` protegida, revisión obligatoria (humana + segundo agente), commits firmados y gitleaks.
- **Dependencias:** versiones fijadas, SBOM CycloneDX y Trivy, que falla el build con severidad alta.
- **Código:** SAST (Semgrep), **fuzzing del parser ISO 8583** con Jazzer y DAST (OWASP ZAP) contra la API del wallet.
- **Infraestructura:** checkov sobre Terraform y Compose (configuración insegura: contenedores root, puertos abiertos,
  secretos en claro).

### 7.11 Auditoría
- Logs de auditoría de aplicación (quién, qué, cuándo, RRN) en CloudWatch Logs del emulador y en Loki en Compose.
- pgaudit en ambas bases.
- La cadena de hash y sus anclas como evidencia de integridad del ledger.

### 7.12 Cómo se prueba la seguridad (todo local)
| Nivel | Dónde | Qué verifica |
|---|---|---|
| 1. Estático | CI, en cada PR | checkov, Semgrep, gitleaks, SBOM + Trivy, test de PAN en logs, teoremas Lean (incluido el 7) |
| 2. Dinámico | Compose, nightly | **Tests negativos de conectividad** (p. ej. desde qr-service no se llega a la base del vault), mTLS rechaza clientes sin certificado o con identidad no permitida, MAC inválido rechazado, replay rechazado, permisos de base (`UPDATE` del ledger falla), fuzzing Jazzer largo, ZAP |
| 3. Pentest | Compose atacado desde el **ARTEX lab** (lo resuelve el humano aparte, fuera de este repo) | Ataques reales contra gateway, wallet, Kafka, bases y pipeline |

### 7.13 Respuesta a incidentes
Runbooks en `docs/runbooks/`: compromiso de claves (rotar y revocar certificados de terminales), fuga de PAN,
ruptura de la cadena de hash y caída de un emisor. Cada runbook se ensaya al menos una vez en Compose.

### 7.14 Mapeo a PCI DSS v4.0.1 (didáctico, no es una certificación)
| Requisito | Dónde se cubre |
|---|---|
| 1 Controles de red | 6 (redes de Compose), 7.2 |
| 2 Configuraciones seguras | 7.7, checkov |
| 3 Protección de datos guardados | 7.3, 7.4 |
| 4 Cifrado en tránsito | 7.6 |
| 5 Malware | Imágenes mínimas, Trivy |
| 6 Desarrollo seguro | 7.10 |
| 7 y 8 Acceso y autenticación | 7.5, 7.6, 7.8 |
| 10 Logs y monitoreo | 7.11 |
| 11 Pruebas de seguridad | 7.12 |
| 12 Políticas | `docs/security/` y runbooks |

---

## 8. Resiliencia — modos de falla

| Falla | Comportamiento esperado | Dónde se prueba |
|---|---|---|
| Emisor lento o caído | Timeout → reverso 0420 desde el gateway; STIP | Compose (Toxiproxy) |
| Respuesta perdida | Reintento; el emisor devuelve la respuesta guardada | Compose + teorema 2 |
| Kafka caído | El outbox acumula y drena sin pérdida | Compose |
| Reinicio a mitad del clearing | Se reanuda sin duplicar | Compose |
| Reverso antes que la original | Original rechazada, saldo intacto | Teorema 3 + test |
| Manipulación del ledger | La conciliación detecta la ruptura contra las anclas | Teorema 6 + test |
| Mensaje con MAC inválido | Rechazado sin efecto | Teorema 7 + test |
| Token-vault caído | Las tarjetas nuevas no se autorizan; las tokenizadas recientes se resuelven desde una caché cifrada en memoria del gateway (TTL corto) | Compose |

---

## 9. Observabilidad
OpenTelemetry con el **RRN como atributo de traza**: CloudWatch y X-Ray en el emulador; Prometheus, Grafana, Tempo y
Loki en Compose. Métricas de negocio: aprobación, códigos de respuesta, % de STIP, reversos, lag del outbox,
diferencias de conciliación, estado de la cadena de hash y MAC inválidos. **Nunca** datos de tarjeta en trazas ni
métricas.

---

## 10. Pipeline
1. **Build:** `mvn verify` + `lake build` (Lean) + `#print axioms`.
2. **Tests basados en modelo:** Java contra Lean.
3. **Seguridad nivel 1:** checkov, Semgrep, gitleaks, SBOM + Trivy, test de PAN, fuzzing corto.
4. **Imágenes:** build reproducible → firma → push a ECR del emulador por digest.
5. **Emulador:** levantar la versión fijada → `terraform apply` → smoke tests → `terraform destroy`.
6. **Compose (nightly):** seguridad nivel 2, carga, chaos.
7. **Pentest:** desde el ARTEX lab, a cargo del humano y fuera de este repo.

---

## 11. Configuración del emulador

> Correr desde **WSL2 (Ubuntu)**. La documentación asume un shell POSIX y hay paquete `.deb`. Para Docker no hay
> imagen publicada: se construye desde un Dockerfile basado en `amazonlinux:2023-minimal` que instala el RPM.

```bash
docker run --rm --memory=2g --memory-swap=2g -p 127.0.0.1:9297:9297 \
  -e HOME="$HOME" -v "$HOME/.aws/emulator:$HOME/.aws/emulator" aws-emulator -p 9297
# Bases de datos, MSK y otros endpoints propios: -e EMULATOR_LISTENER_PORT_RANGE=<ini>-<fin> + publicar ese rango

export AWS_ENDPOINT_URL=https://127.0.0.1:9297
export AWS_SHARED_CREDENTIALS_FILE=~/.aws/emulator/9297/emulator_credentials
export AWS_CONFIG_FILE=~/.aws/emulator/9297/config
export AWS_CA_BUNDLE=~/.aws/emulator/9297/ca.pem
export AWS_EC2_METADATA_DISABLED=true
export AWS_DISABLE_HOST_PREFIX_INJECTION=true
export AWS_REGION=us-east-1 AWS_DEFAULT_REGION=us-east-1
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_PROFILE
export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=$HOME/.aws/emulator/9297/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12"

aws sts get-caller-identity   # → 000000000000
curl --cacert ~/.aws/emulator/9297/ca.pem https://127.0.0.1:9297/__admin/health   # → ok
```

**Terraform:** el provider de AWS toma `AWS_ENDPOINT_URL` y `AWS_CA_BUNDLE` del entorno (documentación oficial del
provider). Solo hace falta un override:

```hcl
# infra/provider_override.tf
provider "aws" {
  s3_use_path_style = true   # el emulador exige path-style; no hay variable de entorno para esto
}
```

El state de Terraform es local y descartable (el emulador pierde todo al apagarse). Desactivar la telemetría del
emulador.

---

## 12. Spike de M0
Cada punto es un test automatizado en `infra/spike/`:
- [ ] ECS Fargate corre una imagen propia desde ECR (por digest).
- [ ] RDS PostgreSQL: JDBC con `sslmode=verify-full`; el trigger bloquea `UPDATE`; el usuario de aplicación no puede hacer DDL.
- [ ] MSK: productor y consumidor Java con TLS; orden por partición.
- [ ] ElastiCache: SET con TTL usando TLS + AUTH.
- [ ] NLB TCP: conexión ISO 8583 persistente al gateway (si falla, Cloud Map directo).
- [ ] Payment Cryptography: GenerateMac / VerifyMac y claves DUKPT.
- [ ] ACM Private CA: emitir certificados de servicio y de terminal.
- [ ] AWS Backup Vault Lock: un recovery point retenido no se puede borrar.
- [ ] S3 Object Lock: `DeleteObjectVersion` sobre un objeto retenido falla. Si no, se descarta como ancla.
- [ ] `terraform apply` / `destroy` limpio con variables de entorno más `provider_override.tf`.

Resultado en `docs/adr/0001-entorno-aws-emulado.md`. **Fijar la versión del emulador.**

---

## 13. Riesgos
| Riesgo | Impacto | Mitigación |
|---|---|---|
| Confundir "desplegado en el emulador" con "seguro" | Falsa sensación de seguridad | La seguridad se prueba en Compose (3.16, 7.12) |
| El emulador cambia entre versiones | Despliegues rotos | Versión fijada + spike automatizado |
| Fuga de PAN en logs o trazas | Incidente PCI | Filtro en el logger + test que falla el build + PAN de prueba |
| Claves en claro en algún punto | Compromiso total | Operaciones por referencia; revisión en el modelo de amenazas |
| Cuello de botella en la cadena de hash | No llegar a 500 TPS | Medir; particionar + raíz Merkle |
| Alcance excesivo para una persona | No se termina | Milestones; lo que no aporta se descarta explícitamente (AWS real, Dependabot, contracargos, demos) y el pentest va aparte |

---

## 14. Índice de ADRs
| ADR | Decisión |
|---|---|
| 0001 | Entorno AWS emulado + resultados del spike |
| 0002 | Java 21 + jPOS |
| 0003 | Ledger de doble entrada inmutable en PostgreSQL |
| 0004 | Cadena de hash con anclas externas (no blockchain) |
| 0005 | Kafka particionado por cuenta + outbox |
| 0006 | Idempotencia por clave natural ISO 8583 |
| 0007 | Timeouts escalonados y reverso desde el gateway |
| 0008 | Stand-in processing |
| 0009 | Token-vault dedicado y alcance PCI mínimo |
| 0010 | Redis solo para estado no crítico |
| 0011 | Lean 4 (7 teoremas) + tests basados en modelo |
| 0012 | ECS Fargate en lugar de EKS |
| 0013 | NLB para ISO 8583, ALB para REST |
| 0014 | Payment Cryptography detrás de interfaces; hsm-mock para traducir PIN |
| 0015 | Terraform en lugar de CloudFormation/CDK |
| 0016 | Una región y una cuenta |
| 0017 | Jerarquía de claves y DUKPT |
| 0018 | mTLS interno con ACM Private CA |
| 0019 | FAPI 2.0 + DPoP para la API del wallet |
| 0020 | La seguridad se prueba en Compose, en tres niveles locales |

# ADRs

Formato: contexto → decisión → consecuencias. Estado: `Propuesto` (borrador del agente) → `Aceptado` (revisado por
el humano) → `Reemplazado por NNNN`. Índice completo en `arquitectura-punta-a-punta.md` §14.

| ADR | Decisión | Estado |
|---|---|---|
| [0002](0002-java21-jpos.md) | Java 21 + jPOS (línea 2.1.x) | **Aceptado** |
| [0003](0003-ledger-doble-entrada.md) | Ledger de doble entrada inmutable en PostgreSQL | **Aceptado** |
| [0004](0004-cadena-de-hash.md) | Cadena de hash con anclas externas | **Aceptado** |
| [0006](0006-idempotencia.md) | Idempotencia por clave natural ISO 8583 | **Aceptado** |
| [0007](0007-reversos-desde-el-gateway.md) | Timeouts escalonados, reversos solo desde el gateway, SAF por Kafka | **Aceptado** |
| [0011](0011-lean-y-tests-basados-en-modelo.md) | Lean 4 + tests basados en modelo | **Aceptado** |
| [0021](0021-lock-por-cuenta.md) | Lock por cuenta con advisory locks en lugar de SERIALIZABLE | **Aceptado** |
| [0022](0022-observabilidad.md) | Observabilidad: OpenTelemetry + logs JSON ECS + Prometheus | **Aceptado** |
| [0023](0023-imagenes-de-contenedor.md) | Imágenes distroless + JRE jlink + AppCDS | **Aceptado** |
| [0024](0024-verificacion-de-pin-en-el-cde.md) | Verificación de PIN en el CDE con PVV por token (propuesta A) | **Aceptado** |
| [0025](0025-stip-sin-pin-y-advices.md) | STIP solo sin PIN, advice durable antes de aprobar | **Aceptado** |
| [0026](0026-qr-sin-confirmacion-no-se-libera-ni-acredita.md) | QR: sin confirmación no se libera ni se acredita dinero | **Aceptado** |
| [0018](0018-mtls-interno.md) | mTLS interno y de terminales, identidad SPIFFE por CA, allowlist por operación; Kafka SCRAM + SAN, Postgres con certificado, CRL | **Aceptado** |
| [0027](0027-acumulado-stip-compartido.md) | Acumulado diario de STIP compartido entre instancias (Postgres) | **Aceptado** |
| [0028](0028-pipeline-de-verificacion.md) | Pipeline de verificación con un solo comando (tests, Lean, Sonar, Trivy, fuzzing, ZAP activo, Faraday) | **Aceptado** |
| [0029](0029-spring-boot-4.md) | Migración a Spring Boot 4.1 (Framework 7, Jackson 3) | **Aceptado** |
| [0030](0030-terminal-comprometida.md) | Detección y aislamiento de una terminal comprometida (cuarentena automática, revocación humana) | Aceptado |
| [0031](0031-caos-y-carga.md) | Caos y carga sobre el Compose (Toxiproxy en un overlay), un verificador de invariantes | **Aceptado** |
| [0032](0032-cache-de-tokens-del-gateway.md) | Caché de tokens del gateway (HMAC del PAN, solo con el vault caído, TTL corto) | **Aceptado** |
| [0033](0033-cadena-de-hash-particionada.md) | Cadena de hash particionada (16 cadenas, formato v2, raíz Merkle) | **Aceptado** |
| [0019](0019-fapi2-dpop-wallet.md) | FAPI 2.0 + DPoP para la API de la wallet (Keycloak, resource server en qr-service) | **Aceptado** |
| [0034](0034-rate-limiting-wallet.md) | Rate limiting de la wallet en la aplicación, con Valkey y respaldo local | **Aceptado** |
| [0035](0035-adaptadores-aws-y-terraform.md) | Adaptadores AWS (KMS, S3 Object Lock, ACM Private CA, ALB) y Terraform en aws-emulator | **Aceptado** |
| [0036](0036-despliegue-ecs-y-kubernetes.md) | Despliegue: topología AWS completa (ECS) en Terraform y el switch en Kubernetes con Helm | **Aceptado** |

Los ADR 0001, 0005, 0008–0010, 0012–0017 y 0020 quedan para cuando se implemente su parte (la infraestructura y la
seguridad de red los define el humano).

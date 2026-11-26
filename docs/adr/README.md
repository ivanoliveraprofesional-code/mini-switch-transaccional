# ADRs

Formato: contexto → decisión → consecuencias. Estado: `Propuesto` (borrador del agente) → `Aceptado` (revisado por
el humano) → `Reemplazado por NNNN`. Índice completo en `arquitectura-punta-a-punta.md` §14.

| ADR | Decisión | Estado |
|---|---|---|
| [0002](0002-java21-jpos.md) | Java 21 + jPOS (línea 2.1.x) | Propuesto |
| [0003](0003-ledger-doble-entrada.md) | Ledger de doble entrada inmutable en PostgreSQL | Propuesto |
| [0004](0004-cadena-de-hash.md) | Cadena de hash con anclas externas | Propuesto |
| [0006](0006-idempotencia.md) | Idempotencia por clave natural ISO 8583 | Propuesto |
| [0007](0007-reversos-desde-el-gateway.md) | Timeouts escalonados, reversos solo desde el gateway, SAF por Kafka | Propuesto (nuevo) |
| [0011](0011-lean-y-tests-basados-en-modelo.md) | Lean 4 + tests basados en modelo | Propuesto |
| [0021](0021-lock-por-cuenta.md) | Lock por cuenta con advisory locks en lugar de SERIALIZABLE | Propuesto (nuevo) |
| [0022](0022-observabilidad.md) | Observabilidad: OpenTelemetry + logs JSON ECS + Prometheus | Propuesto (nuevo) |
| [0023](0023-imagenes-de-contenedor.md) | Imágenes distroless + JRE jlink + AppCDS | Propuesto (nuevo) |
| [0024](0024-verificacion-de-pin-en-el-cde.md) | Verificación de PIN en el CDE con PVV por token (propuesta A) | **Aceptado** |
| [0025](0025-stip-sin-pin-y-advices.md) | STIP solo sin PIN, advice durable antes de aprobar | Propuesto (nuevo) |
| [0026](0026-qr-sin-confirmacion-no-se-libera-ni-acredita.md) | QR: sin confirmación no se libera ni se acredita dinero | Propuesto (nuevo) |

Los ADR 0001, 0005, 0008–0010 y 0012–0020 quedan para cuando se implemente su parte (la infraestructura y la
seguridad de red los define el humano).

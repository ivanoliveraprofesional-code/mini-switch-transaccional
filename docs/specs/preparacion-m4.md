# Preparación de M4: trazas del outbox, reversos con otra huella y warm-up

> Estado: **implementado** (2026-11-28). Prioridad 1 acordada con el humano (agent-log, sesión 9): lo que hace que
> los chaos tests de M4 se puedan leer. Decisiones de detalle: **[DECISIÓN DEL AGENTE]**. Amplía ADR 0022
> (observabilidad) y ADR 0023 (imágenes: healthcheck).

## Alcance
1. **El evento del outbox sigue la traza de la autorización.** Hoy `OutboxRelay` publica en `ledger.events` con una
   traza nueva: en un chaos test no se puede seguir una autorización hasta la conciliación.
2. **Reversos sin efecto por huella distinta** (pendiente de la spec M2): un 0420 que referencia una original
   aprobada pero con otros datos (importe, tarjeta) no tiene efecto, y hoy no se distingue de los demás "sin efecto".
   Puede ser fraude o una terminal defectuosa.
3. **Warm-up antes de estar listo.** Después de un arranque en frío la primera autorización tardó 20 s en el emisor
   (agent-log, sesión 6): JVM fría, primeros handshakes TLS, disco mecánico. El router cortó a los 8 s y el gateway
   reversó. Un servicio no debe recibir tráfico hasta haber hecho esos primeros pasos.

Fuera de alcance: cambiar la semántica del reverso (el efecto sigue siendo `NO_EFFECT`; el modelo Lean no cambia) y
hacer que el detector de terminales use esta señal (puede ser una regla D7 más adelante).

## 1. Traza del outbox
- Al encolar un evento, el emisor guarda el contexto de propagación de la traza en curso (W3C `traceparent` y el
  baggage `rrn`) en `outbox_event.trace_context` (jsonb, V9). Sin traza en curso (p. ej. una carga de fondos
  administrativa) queda vacío.
- El relay publica cada evento dentro de un span `outbox.publish` hijo de ese contexto: el registro de Kafka lleva el
  `traceparent` de la misma traza, y los logs del relay llevan el `traceId` y el `rrn` de la autorización.

## 2. Reversos sin efecto: causa
`switch_issuer_reversal_seconds` agrega el tag de baja cardinalidad `cause` cuando el efecto es `no_effect`:

| `cause` | Cuándo |
|---|---|
| `fingerprint_mismatch` | la original existe y su huella es distinta |
| `original_declined` | la original existe con la misma huella pero no dejó hold (rechazada) |
| `hold_not_active` | la original aprobada tiene el hold ya liberado o capturado |
| `invalid_replacement` | reverso parcial cuyo importe dispensado no es menor al hold |
| `none` | cualquier otro efecto (released, partial, tombstone, duplicate, collision) |

Alerta `ReversalFingerprintMismatch` (warning): cualquier `fingerprint_mismatch` en 10 minutos.

## 3. Warm-up
- `libs/switch-observability` corre, antes de que la aplicación quede lista (readiness `ACCEPTING_TRAFFIC`), las
  tareas `WarmUp` que registre cada servicio, en orden y con un presupuesto total (`switch.warmup.budget`, 60 s).
  Una tarea que falla o se pasa del presupuesto se registra (log WARN y métrica) y **no impide arrancar**: el
  warm-up mejora la latencia, no es una precondición de seguridad.
- Métrica `switch_warmup_seconds{task, outcome}` (`ok` / `failed` / `skipped` por presupuesto agotado).
- Tareas: emisor (pool de Postgres con TLS y las consultas del camino de autorización, solo lectura; handshake con el
  vault del PIN); router (canal gRPC con el emisor: handshake mTLS); gateway (handshake con el vault, metadatos de
  Kafka de `auth.requests`); qr-service (canal gRPC con el emisor). Ninguna tiene efectos. clearing-recon no: llama
  al emisor una vez por día con 120 s de deadline. Un canal gRPC en `TRANSIENT_FAILURE` (servidor caído o TLS
  rechazado) falla enseguida, sin esperar el backoff.
- El relay del outbox envía con el `Producer` directo y pone él mismo el `traceparent`: la observación de
  `KafkaTemplate` no toma como padre un span que no sea una Observation y abría una traza nueva (lo atrapó P1).
- El HEALTHCHECK de las imágenes pasa de liveness a **readiness**: Compose (`depends_on: service_healthy`) no da
  por sano un servicio que todavía no terminó el warm-up.

## Criterios de aceptación → tests
| Id | Criterio | Test |
|---|---|---|
| P1 | El `HoldPlaced` de una autorización llega a `ledger.events` con un `traceparent` de la misma traza que la autorización | `SwitchEndToEndIT` |
| P2 | El contexto se guarda con el evento; sin traza en curso queda vacío y el evento se publica igual | `JdbcIssuerStoreIT` (c1b), `SwitchEndToEndIT` |
| P3 | El contexto guardado en el outbox nunca contiene PAN ni token (lista cerrada de campos) | `TraceContextCaptureTest` |
| R1 | Un reverso con otra huella que la original aprobada no tiene efecto y queda con `cause=fingerprint_mismatch` | `ReversalTest`, `IssuerGrpcServiceTest` |
| R2 | Los otros "sin efecto" se distinguen (`original_declined`, `hold_not_active`) y el modelo Lean no cambia | `ReversalTest`, `LeanModelProperties` |
| W1 | La aplicación no está lista (readiness 503) mientras corre el warm-up y sí después | `WarmUpTest` |
| W2 | Una tarea que falla o agota el presupuesto no impide arrancar y queda en la métrica; un canal gRPC sin handshake falla rápido | `WarmUpTest`, `GrpcMtlsTest` |
| W3 | Después de un `compose up` desde cero, el primer retiro se aprueba (el pipeline ya no hace un demo de calentamiento) | `scripts/pipeline.sh dast` |

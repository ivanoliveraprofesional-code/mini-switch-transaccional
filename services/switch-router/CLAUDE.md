# switch-router

Ruteo por BIN (sobre el token, que preserva el BIN) y llamada gRPC al emisor con deadline de 8 s.

- Nunca origina reversos (ADR 0007). Ante emisor caído/lento → `StandInProcessor` (ADR 0025): solo sin PIN, nunca
  consultas, límites por operación y por día; el advice se guarda en `auth.advices` ANTES de responder 00 (si falla → 91).
  Si STIP no aplica → 91 y el gateway reversa. `AdviceListener` reenvía los advices con el mismo esquema que los reversos.
- `ReversalListener` es el "forward" del SAF: consume `auth.reversals` y llama `Reverse`. Emisor caído ⇒ la excepción
  hace que `reversalListenerFactory` reintente con backoff 0,5 s → 30 s sin commit (bloquea la partición a propósito).
  Formato inválido ⇒ `auth.reversals.DLT`. Sin ruta ⇒ se descarta (la original tampoco llegó a un emisor).
- `RoutingTable` es inmutable y versionada; cada decisión loguea la versión de tabla usada.
- Kafka: consume `auth.requests` (clave = token, orden por tarjeta) y responde por el reply topic del gateway (`@SendTo`).
  Cada partición se procesa en serie contra el emisor: las particiones (24, `init.sh`) y `router.requests-concurrency`
  son el techo de TPS (con 3 la carga de M4 midió 5 TPS).
- Acumulado diario de STIP (ADR 0027): `StipCounter`; en producción `JdbcStipCounter` sobre la base propia del router
  (upsert condicionado, atómico entre instancias). Si la base no responde, STIP rechaza (91): nunca aprobar sin
  registrar el consumo. `router.stip.shared-counter=false` (memoria) es solo para desarrollo. La base del router no
  entra en el health (el ruteo normal no la usa). Tests: `StandInTest`, `RouterStipIT` (dos instancias, Postgres real).
- mTLS (ADR 0018): al emisor va como `svc/switch-router` (Authorize, Reverse, Advise).

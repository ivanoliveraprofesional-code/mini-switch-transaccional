# switch-router

Ruteo por BIN (sobre el token, que preserva el BIN) y llamada gRPC al emisor con deadline de 8 s.

- Nunca origina reversos (ADR 0007). Ante emisor caído/lento responde 91 (el gateway reversa). STIP + 0120: pendiente.
- `ReversalListener` es el "forward" del SAF: consume `auth.reversals` y llama `Reverse`. Emisor caído ⇒ la excepción
  hace que `reversalListenerFactory` reintente con backoff 0,5 s → 30 s sin commit (bloquea la partición a propósito).
  Formato inválido ⇒ `auth.reversals.DLT`. Sin ruta ⇒ se descarta (la original tampoco llegó a un emisor).
- `RoutingTable` es inmutable y versionada; cada decisión loguea la versión de tabla usada.
- Kafka: consume `auth.requests` (clave = token, orden por tarjeta) y responde por el reply topic del gateway (`@SendTo`).

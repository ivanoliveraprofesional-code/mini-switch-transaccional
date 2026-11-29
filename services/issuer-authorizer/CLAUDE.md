# issuer-authorizer

Autoriza contra cuentas. Fuera del CDE: solo ve tokens.

- Núcleo: `domain/AuthorizationEngine` (sin Spring). Se corresponde 1:1 con `formal/Switch/Authorizer.lean`;
  cambiar el orden de chequeos o los efectos rompe `LeanModelProperties` a propósito.
- Una transacción por autorización, READ COMMITTED + locks explícitos en este orden (no cambiarlo: deadlocks):
  1. fila de `processed_message` (INSERT ... ON CONFLICT), 2. advisory lock de la cuenta, 3. la cabeza de SU cadena
  (`ledger_chain_shard` FOR UPDATE, ADR 0033; antes `ledger_chain_head`, que quedo congelada como cabeza v1).
- `issuer_app` no tiene UPDATE sobre `account` ni UPDATE/DELETE sobre el ledger: no "arreglar" un test agregando grants.
- Hash chain (ADR 0033): 16 cadenas v2 (`HashChain.chainOf`: por cuenta, todos los journals de una cuenta en la misma)
  que arrancan en la cabeza de la cadena v1 congelada; `seq` global de la secuencia `ledger_seq` (no entra en el hash
  v2). `HashChain.canonical` (v1) y `canonicalV2` son formatos versionados. Cambiar cualquiera invalida las cadenas:
  requiere ADR y un "v2" nuevo, nunca editar v1.
- Timestamps a la base siempre como `OffsetDateTime` UTC truncado a microsegundos (el hash depende del round-trip exacto).
- Reversos (M2, `AuthorizationEngine.reverse` ↔ `Switch.reverse`): orden de locks fila del reverso → fila de la original
  (`tombstoneOrFind`, espera a un 0200 en vuelo) → cuenta → cabeza. La huella del reverso se calcula con
  `asOriginal()`. Una lápida es una fila normal de `processed_message` con 12: la original tardía la rechaza la regla de
  idempotencia. Siempre se acusa 00 (advice) salvo colisión (94).
- PIN (ADR 0024): regla después de 57; `PinVerification` (HTTP al vault) — nunca aprobar sin verificar (96). La
  llamada al vault se hace ANTES de abrir la transacción (`precheckPin`, spec M4: no retener locks durante el HTTP); la
  decisión se toma adentro con el PVV lockeado y, si cambió en el medio, se vuelve a verificar.
  `issuer_app` solo puede actualizar `card_pin.failed_tries`.
- Advice 0120 (`advise`, ADR 0025): hold forzado (`stand_in`), sin límite ni fondos; `linkHold` lo ata a la original.
  Reverso parcial: `reduceHold` (un trigger impide que un hold crezca).
- Clearing (`ClearingService`): cada hold en su transaccion; una falla transitoria de la base (lock o timeout) se
  reintenta hasta 3 veces antes de cortar la corrida (la captura es idempotente).
- Tests: `AuthorizationEngineTest` + `ReversalTest` + `PinStipPartialTest` (aceptación, en memoria), `LedgerTest`, `LeanModelProperties` (Java vs Lean,
  con cobertura obligatoria de los 5 efectos del reverso),
  `JdbcIssuerStoreIT` (Postgres real: concurrencia, permisos, triggers, manipulación, original vs reverso concurrentes).
- Outbox (spec preparacion-m4): `enqueue` guarda el contexto W3C de la traza en curso (`TraceContextCapture`, lista
  cerrada: traceparent, tracestate, rrn del baggage) y `OutboxRelay` publica en un span hijo con el Producer directo.
  Reversos sin efecto llevan su causa (`NoEffectCause`, solo observabilidad: el modelo Lean no cambia).
- Warm-up: pool de Postgres (solo lecturas) y handshake con el vault del PIN antes de estar listo.
- mTLS (ADR 0018): el gRPC exige certificado de la CA de servicios y aplica `IssuerAccess.ALLOWLIST` por RPC
  (Authorize/Reverse: router y qr-service; Advise: router; Credit: qr-service; Capture: clearing-recon). Cambiar la tabla
  es una decisión de seguridad (ADR). Al vault (PIN) va como `svc/issuer-authorizer` con `SwitchTls.httpRequestFactory`.
  Tests: `IssuerGrpcMtlsTest`.

# M5 — Clearing y conciliación

> Estado: **implementado** (2026-11-25) y **aceptado por el humano** (2026-11-26). Modelo formal: `Switch.capture` en `formal/Switch/Authorizer.lean`
> (teoremas 8a–8c). Servicio: `services/clearing-recon`.

## Corrida diaria (día de negocio D)
1. **Captura** (emisor, rpc `Capture`): todo hold ACTIVE con fecha ≤ D pasa a CAPTURED con un journal
   `CAPTURE` (SYS-HOLDS −x, SYS-SETTLEMENT +x). El cliente no cambia (8b). Idempotente (8a).
   Un hold de STIP que la cuenta no cubre no se captura: queda como **exposición** (excepción) y se reintenta.
2. **Verificación independiente de la cadena de hash**: con `recon_ro` (solo lectura) se recalcula **toda** la cadena
   desde el génesis con el mismo formato canónico v1 (`libs/ledger-core`): detecta un asiento viejo alterado aunque no se
   toquen los hashes. Y los `entry_hash` anclados tienen que seguir iguales: detecta una cadena reescrita entera con
   hashes recalculados. Si algo falla: excepción `LEDGER_INVALIDO` (crítica) y no se emite archivo.
3. **Ancla externa**: (seq, entry_hash) de la cabeza queda en la base de conciliación y en el archivo.
4. **Archivo de clearing** `clearing-YYYYMMDD.csv`: un renglón por hold capturado ese día, desde el **ledger**
   (importe, rrn, terminal, stan, seq del journal) más el token y el código de autorización del **evento**
   `HoldPlaced`. Solo tokens, nunca PAN. Trailer con cantidad, total, ancla y SHA-256 del contenido.
   Determinista: correr dos veces el mismo día da el mismo archivo.
5. **Conciliación tripartita**: ledger (emisor) ↔ eventos (`ledger.events`, guardados en la base de conciliación)
   ↔ reportes de terminal (journal electrónico del día). Las diferencias van a `recon_exception` con causa probable.
6. **Cierre de sesiones QR** abiertas (ADR 0026) con la evidencia del reporte de la terminal.
7. **Purga** de idempotencia (emisor, diaria): `purge_processed_messages(330)`; la base solo acepta entre 300 y 360 días. La clave usa MMDD y se repite cada año: con más de un año de retención, una transacción legítima con el mismo STAN recibiría 94 (V8 corrige el default 400 de V7).

## Reglas de conciliación
| Código | Condición | Causa probable |
|---|---|---|
| `DEBITO_SIN_DISPENSADO` | hold capturado, la terminal reportó el día y no lo tiene | la terminal no dispensó: corresponde devolución |
| `DISPENSADO_PARCIAL` | la terminal dispensó menos que lo capturado | faltó el reverso parcial (campo 95) |
| `DISPENSADO_SIN_DEBITO` | la terminal dispensó y no hay hold capturado ni activo | reverso posterior al dispensado o mensaje perdido: pérdida |
| `TERMINAL_SIN_REPORTE` | hay holds de una terminal que no reportó el día | no se puede conciliar: pedir el journal |
| `EVENTO_FALTANTE` | hold en el ledger sin `HoldPlaced` | outbox demorado o perdido |
| `EVENTO_HUERFANO` | `HoldPlaced` sin hold en el ledger | evento de otro entorno o ledger manipulado |
| `STIP_SIN_COBERTURA` | hold de STIP no capturado por falta de fondos | cobranza |
| `QR_SIN_CONFIRMAR` | sesión QR abierta y la terminal no reportó | sin evidencia: no se libera ni se acredita |
| `LEDGER_INVALIDO` | la cadena de hash no verifica o un ancla cambió | manipulación retroactiva del ledger |

Las sesiones QR AUTHORIZED se cierran como DISPENSED si el reporte las incluye y NOT_DISPENSED (reverso) si la
terminal reportó y no están. Si el reporte dice menos que lo autorizado, DISPENSED con `dispensedMinor`: qr-service
reversa la diferencia antes de la captura (spec `qr-reverso-parcial.md`) y no queda `DISPENSADO_PARCIAL`; si dice más,
`DISPENSADO_SIN_DEBITO` por el exceso. Los depósitos PENDING_VERIFICATION se acreditan por el importe del arqueo del
reporte (VERIFIED) o se rechazan si la terminal reportó 0 o no los incluye.

## API (clearing-recon)
- `PUT /v1/terminals/{terminalId}/journal/{fecha}`: reporte del día (inmutable: el mismo contenido es idempotente,
  otro contenido es 409).
- `POST /internal/v1/clearing/{fecha}/run` y cron diario `recon.clearing.cron`.
- `GET /internal/v1/clearing/{fecha}`: resumen de la corrida y excepciones.

## Aceptación
K1–K8 (`CaptureTest`), R1–R10 (`ReconcilerTest`), archivo (`ClearingFileTest`), cadena (`ChainAuditTest`),
`ClearingReconIT` (Postgres x2 + gRPC falso), `ClearingEndToEndIT` (emisor real, qr-service real, Kafka).

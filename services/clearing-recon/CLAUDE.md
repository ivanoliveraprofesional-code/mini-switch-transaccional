# clearing-recon (M5)

Clearing diario y conciliación tripartita. Fuera del CDE: solo tokens. Spec: `docs/specs/M5-clearing.md`.

- Núcleo sin Spring: `domain/DailyClearing` (orquesta), `Reconciler` (función pura con las reglas R1–R10),
  `ClearingFile` (archivo determinista con ancla). Los adaptadores están en `adapter/`.
- **Orden de la corrida (no cambiarlo: es por la plata)**: cerrar sesiones QR con evidencia → `relay` de qr-service →
  `notCapturable` → `Capture` excluyendo esos holds → verificar cadena → anclar → archivo → conciliar. Un reverso que
  llega después de capturar no devuelve dinero (teorema 8c).
- El ledger se lee con `recon_ro` (solo SELECT, datasource `readOnly`). La conciliación **nunca** escribe el ledger:
  pide la captura al emisor por gRPC.
- Cadena: se recalcula **toda** desde el génesis con `libs/ledger-core` (mismo formato canónico v1 que el emisor) y se
  comparan las anclas guardadas. Si falla: `LEDGER_INVALIDO`, sin archivo. No optimizar a "solo desde la última ancla":
  eso deja pasar un asiento viejo alterado sin tocar los hashes (lo atrapó `ClearingReconIT`).
- Repetible: la corrida es una función de los hechos. Las excepciones del día se reemplazan; las anclas son append-only.
- Reportes de terminal inmutables (mismo contenido = idempotente, otro = 409).
- Métricas como gauges de la última corrida (`switch_recon_chain_valid`, `switch_recon_exceptions{kind}`): repetir la
  corrida no infla nada. Alertas en `observability/prometheus/alerts.yml`.
- Tests: `ReconcilerTest`, `DailyClearingTest`, `ClearingFileTest`, `ClearingReconIT` (Postgres del emisor con V1–V7 +
  el propio), `e2e-tests/ClearingEndToEndIT` (todo real con Kafka).
- mTLS (ADR 0018): HTTPS con certificado obligatorio; el journal lo sube solo `terminal/<id>` == id de la ruta y
  `/internal/**` es de `svc/ops`. Al emisor (gRPC) y a qr-service (HTTPS) va como `svc/clearing-recon`.
- ADR 0030: D6 (`TerminalMoneyRule`, funcion pura: 2+ diferencias de dinero de una terminal en el dia) despues de
  cada corrida; `ReconTerminalGuard` publica en `terminal.status` validando con `TerminalStatus.next`. API de
  operaciones (solo `svc/ops`): `GET/POST /internal/v1/terminals/{id}[/quarantine|/release]` (409 si la transicion no
  existe, 503 si Kafka no acepto: la accion no se da por hecha).
- Archivo: con `recon.clearing.s3-bucket`, `adapter/S3FileSink` (M6, ADR 0035) a `clearing/<nombre>` con checksum
  SHA-256; la retencion la pone el bucket (Object Lock COMPLIANCE). `verify()` al crear el bean: sin versionado y
  COMPLIANCE el servicio **no arranca**. Sin bucket, `DirectoryFileSink`. Tests: `S3FileSinkIT` (A4-A6).
- Contracargos de `DEBITO_SIN_DISPENSADO`: fuera del switch.

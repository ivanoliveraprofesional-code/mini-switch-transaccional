# M3 — Extracción y depósito con QR

> Estado: **implementado** (2026-11-25) y **aceptado por el humano** (2026-11-26). Modelo formal: `formal/Switch/Qr.lean` (teorema 4) y `Switch.credit` en
> `formal/Switch/Authorizer.lean`. ADR 0026 (cierre de sesiones sin confirmación).

## Alcance
- **Extracción**: la wallet pide un QR por un importe; la terminal lo escanea; el emisor retiene (hold); la terminal
  confirma el dispensado. Si no dispensó, se reversa (compensación de la saga).
- **Depósito**: la wallet pide un QR de depósito; la terminal lo escanea, recibe y cuenta los billetes; el crédito queda
  `PENDING_VERIFICATION` y **no hay efecto en el ledger** hasta que la conciliación verifica el conteo (M5). Recién
  entonces el emisor acredita (0220).
- Fuera de alcance: OAuth 2.1/FAPI de la wallet y mTLS de terminales (ADR 0018), rate limiting por usuario (Redis),
  reverso parcial de una extracción QR. Después: el reverso parcial (spec `qr-reverso-parcial.md`); mTLS de terminales (ADR 0018); la wallet con FAPI 2.0 + DPoP y el
  rate limiting en Valkey (spec `wallet-fapi-rate-limit.md`, ADR 0019 y 0034).

## Token y QR
- Token = `base64url(session_id[16] ‖ expira_epoch_s[8] ‖ tag[16])`, donde
  `tag = HMAC-SHA256(clave, "QR1" ‖ session_id ‖ expira ‖ tipo ‖ wallet ‖ importe ‖ moneda)` truncado a 128 bits.
  La sesión guarda los datos; el token solo los **ata**: si alguien cambia el importe o la wallet en la base o en el
  QR, el tag no verifica. Comparación en tiempo constante.
- TTL **120 s**. Un solo uso: el consumo es un compare-and-set en Postgres
  (`UPDATE qr_session SET state='SCANNED' ... WHERE id=? AND state='CREATED' AND expires_at > now`).
- Formato EMVCo MPM (estándar público): `00` = "01", `01` = "12" (dinámico), `26` = plantilla con `00` = GUID
  `dev.miniswitch.qr` y `01` = token, `52` = MCC 6011, `53` = moneda ISO 4217 numérica, `54` = importe,
  `58` = país, `59` = nombre, `60` = ciudad, `63` = CRC-16/CCITT-FALSE de todo lo anterior incluido "6304".

## Máquina de estados (igual a `Switch.Qr.step`)
| Desde | Evento | Hacia | Tipo |
|---|---|---|---|
| CREATED | scan | SCANNED | ambos |
| CREATED, SCANNED | expire | EXPIRED | ambos |
| SCANNED | approve / decline / unknown | AUTHORIZED / DECLINED / REVERSED | extracción |
| AUTHORIZED | dispensed / notDispensed | DISPENSED / REVERSED | extracción |
| AUTHORIZED | partialDispensed | DISPENSED (con `dispensedMinor`; reverso de la diferencia) | extracción |
| SCANNED | count | PENDING_VERIFICATION | depósito |
| PENDING_VERIFICATION | verify / reject | CREDITED / REJECTED | depósito |

Cualquier otro par se rechaza sin cambiar el estado. Estados finales: DISPENSED, DECLINED, EXPIRED, REVERSED,
CREDITED, REJECTED. `expire` **no** mueve AUTHORIZED ni PENDING_VERIFICATION (ADR 0026).

## Saga con el emisor
- STAN propio de qr-service (secuencia 1..999999), terminal ISO `QRSRV001`, campo 42 = terminal real. Clave de
  idempotencia `(QRSRV001, stan, fecha_local, mti_base)`: un reintento nunca duplica efectos.
- Extracción: `Authorize` 0200 con deadline 8 s (terminal 30 s > qr-service 10 s > emisor 8 s).
  00 ⇒ AUTHORIZED; rechazo ⇒ DECLINED; timeout/no disponible ⇒ REVERSED + reverso 0420 encolado (el emisor
  tolera un reverso antes de la original: lápida, teorema 3).
- Compensación y crédito por **outbox** (`qr_issuer_command`, en la misma transacción que la transición): un relay
  reintenta `Reverse`/`Credit` con backoff hasta que el emisor acusa. Decidir y entregar están separados: la decisión
  es atómica con el estado; la entrega es al-menos-una-vez y el emisor es idempotente.
- Si una aprobación llega cuando la sesión ya expiró (carrera con el barrido), se encola el reverso.
- La wallet usa una tarjeta virtual **sin PIN** (autenticación por wallet + QR); qr-service nunca ve un PAN.

## Reglas de aceptación
| # | Caso | Resultado |
|---|---|---|
| Q1 | Extracción feliz | CREATED → SCANNED → AUTHORIZED → DISPENSED; hold en el emisor |
| Q2 | Segundo escaneo (o concurrente) del mismo QR | rechazado; una sola autorización |
| Q3 | QR vencido | EXPIRED; nunca llega al emisor |
| Q4 | QR adulterado (importe/token/CRC) | rechazado sin efecto |
| Q5 | Emisor rechaza (51) | DECLINED; sin hold |
| Q6 | Emisor no responde | REVERSED; reverso encolado y entregado; saldo intacto |
| Q7 | Terminal no dispensó | REVERSED; hold liberado |
| Q8 | Terminal distinta a la que escaneó confirma | rechazado (403) |
| Q9 | Depósito: escaneo + conteo | PENDING_VERIFICATION; ledger sin cambios |
| Q10 | Conciliación verifica | CREDITED; 0220 por el importe **verificado**; una sola vez aunque se reintente |
| Q11 | Conciliación rechaza | REJECTED; sin crédito |
| Q12 | Confirmación repetida idéntica | idempotente (mismo estado) |
| Q13 | Java == Lean | `QrLeanModelProperties`: estado, eventos aceptados y escaneos iguales en 500 secuencias |

## API
- Wallet: `POST /v1/wallets/{walletId}/qr/withdrawals|deposits` `{amountMinor, currency}` → `{sessionId, qr,
  expiresAt}`; `GET /v1/wallets/{walletId}/qr/sessions/{id}`.
- Terminal: `POST /v1/terminals/{terminalId}/qr/scan` `{qr}`; `.../qr/sessions/{id}/dispense` `{dispensed}`;
  `.../qr/sessions/{id}/count` `{countedMinor}`.
- Conciliación (solo `X-Caller: clearing-recon`): `POST /internal/v1/qr/sessions/{id}/reconciliation`
  `{outcome: DISPENSED|NOT_DISPENSED|VERIFIED|REJECTED, verifiedMinor}`.
- Errores sin detalle (`include-message: never`); nunca se loguea el token completo.

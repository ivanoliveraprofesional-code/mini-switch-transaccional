# Reverso parcial de una extracción QR

> Estado: **implementado** (2026-11-29), pendiente de aceptación humana. Prioridad 2 después de M4 (pedido humano:
> "también el reverso parcial de una extracción QR"). Extiende M3 (`M3-qr.md`) y M5 (`M5-clearing.md`). Modelo
> formal: `Switch.Qr.step` (evento `partialDispensed`, teorema 4) y `Switch.reverse` con campo 95 (teorema 3b, ya existente).

## Problema
Una terminal autorizó una extracción QR por `x` y dispensó `d` con `0 < d < x` (atasco del dispensador, casetes
vacíos). Hoy la terminal solo puede confirmar "dispensé" (se captura `x`: el cliente pierde `x − d`) o "no dispensé"
(se libera todo: el banco pierde `d`). La conciliación lo detecta (`DISPENSADO_PARCIAL`) pero no lo corrige.

El emisor ya sabe hacer el reverso parcial (spec M2, regla 3b): un 0420 con campo 95 = `d` libera `x − d` y deja el
hold activo por `d`. Falta que qr-service lo origine.

## Alcance
- La terminal informa el importe dispensado; qr-service cierra la sesión y encola el reverso parcial.
- La conciliación (M5), con el journal de la terminal, cierra igual una sesión AUTHORIZED que la terminal dispensó
  en parte.
- El clearing captura `d`, no `x`.

Fuera de alcance: dispensar **más** de lo autorizado (es una falla de la terminal: `DISPENSADO_SIN_DEBITO`, pérdida,
como hoy) y el reverso parcial de un depósito (el depósito ya se acredita por el importe verificado).

## Decisiones
- **[DECISIÓN DEL AGENTE]** Evento nuevo `PARTIALLY_DISPENSED` (`partial` en Lean): `AUTHORIZED → DISPENSED`, solo
  extracción. **Sin estado nuevo**: DISPENSED significa "la terminal entregó efectivo y la sesión está cerrada"; el
  importe entregado es un dato de la sesión (`dispensed_minor`, null = todo). Un estado `PARTIALLY_DISPENSED` duplicaría
  todas las reglas de DISPENSED (final, no capturable con reverso pendiente, cierre de conciliación) sin agregar nada
  que el importe no diga.
- El reverso parcial es el mismo comando `REVERSE` del outbox (en la misma transacción que la transición): el relay
  arma el 0420 desde la sesión y, si `dispensed_minor` no es null, le agrega el campo 95. Mismo STAN, misma clave de
  idempotencia y misma huella que la original (el campo 95 no entra en la huella): un reintento no libera dos veces
  (teorema 2 del reverso). Una sesión tiene a lo sumo un `REVERSE` (`UNIQUE (session_id, type)`) y a lo sumo un cierre.
- Mientras el reverso parcial no fue acusado, el hold **no se captura** (`notCapturable` ya incluye toda sesión con un
  `REVERSE` pendiente): si se capturara `x`, el reverso posterior ya no devolvería `x − d` (teorema 8c).
- `dispensed_minor` queda atado igual que el importe: el trigger de la base exige `0 < dispensed_minor < amount_minor`,
  solo en una extracción DISPENSED, y no lo deja cambiar una vez fijado.

## API
- Terminal: `POST /v1/terminals/{terminalId}/qr/sessions/{id}/dispense` `{dispensed, dispensedMinor?}`.

| `dispensed` | `dispensedMinor` | Resultado |
|---|---|---|
| `true` | ausente o `= amountMinor` | DISPENSED (todo) |
| `true` | `0 < d < amountMinor` | DISPENSED con `dispensedMinor = d`; reverso parcial encolado |
| `true` | `0` | REVERSED (igual que `dispensed=false`) |
| `false` | ausente o `0` | REVERSED; reverso total encolado |
| cualquiera | `< 0`, `> amountMinor`, o `false` con `d > 0` | 400 sin efecto |

- Conciliación: `POST /internal/v1/qr/sessions/{id}/reconciliation` `{outcome: DISPENSED, dispensedMinor?}` con las
  mismas reglas. clearing-recon manda `dispensedMinor` cuando el journal de la terminal reporta `0 < d < x`.
- Wallet y vista interna: la sesión expone `dispensedMinor`.

## Reglas de aceptación
| # | Caso | Resultado |
|---|---|---|
| P1 | La terminal dispensó `d < x` | DISPENSED, `dispensedMinor = d`; 0420 con campo 95 = `d`; el cliente queda debitado `d` |
| P2 | Confirmación parcial repetida idéntica | idempotente: mismo estado, un solo reverso |
| P3 | Confirmación con otro importe después de cerrar | 409 sin efecto |
| P4 | `d = x` | DISPENSED sin reverso |
| P5 | `d = 0` | REVERSED; reverso total |
| P6 | `d > x`, `d < 0` o `dispensed=false` con `d > 0` | 400 sin efecto |
| P7 | El emisor no responde al reverso parcial | se reintenta hasta el acuse; mientras tanto el hold no es capturable |
| P8 | Conciliación con journal `0 < d < x` | DISPENSED con `dispensedMinor = d` (sin `DISPENSADO_PARCIAL`: el switch lo corrige) |
| P9 | Clearing después del acuse | captura `d`; el archivo lleva `d` |
| P10 | Java == Lean | `QrLeanModelProperties` con el evento `partialDispensed` |
| P11 | La base rechaza `dispensed_minor` fuera de rango o modificado | trigger |

## Pruebas
`QrServiceTest` (P1–P7 con el emisor falso), `QrLeanModelProperties` (P10), `QrServiceIT` (P1, P2, P11 contra
Postgres), `ReconcilerTest` (P8), `ClearingEndToEndIT` (P1 + P9 con el emisor real: saldo final y archivo).

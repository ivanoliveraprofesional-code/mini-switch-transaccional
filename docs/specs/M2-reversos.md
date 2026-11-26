# Spec M2 — Reversos 0420, store-and-forward y reverso antes de la original

> **Estado: ACEPTADA por el humano (2026-11-26).** Las **[DECISIÓN DEL AGENTE]** quedaron aprobadas. Diseño: `proyecto-mini-switch-transaccional.md` §4.2, arquitectura §3.6,
> ADR 0007.

## Problema
Un 0200 puede quedar con resultado **incierto**: el gateway no recibe respuesta a tiempo, o el router responde 91
porque el emisor no contestó dentro del deadline. El emisor pudo haber aprobado y retenido el dinero (hold) igual. Sin
reverso, el cliente no recibe efectivo pero pierde disponible hasta que el hold venza.

## Alcance
- **Reverso automático (0420) originado por el gateway** cuando el resultado del 0200 es incierto: timeout del router
  (12 s) o respuesta 91.
- **Reverso de la terminal (0420/0421)**: la terminal no recibió respuesta (timeout de 30 s) o no pudo dispensar.
- **Store-and-forward (SAF)** hasta que el emisor acuse recibo.
- **Reverso antes que la original**: el 0420 llega al emisor antes que un 0200 tardío.
- Liberación del hold: journal `HOLD_RELEASE`, hold `RELEASED`, evento `HoldReleased`.

- **Reverso parcial (campo 95)**: la terminal dispenso menos de lo autorizado; se libera solo la diferencia.
- **STIP + advices 0120** (ADR 0025): con el emisor caido, el router aprueba operaciones **sin PIN** con limites
  reducidos y le avisa al emisor despues.
- **SAF durable en el gateway**: journal local con fsync; un reverso acusado sobrevive a un reinicio con Kafka caido.

Fuera de alcance: captura y clearing (M5).

## Perfil ISO 8583 del reverso
**[DECISIÓN DEL AGENTE]** El 0420 es una **copia del 0200 original** (mismos campos 3, 4, 11, 12, 13, 37, 41, 42 y 49)
más:

| Campo | Contenido |
|---|---|
| 7 | fecha/hora de transmisión del reverso (cambia en cada reintento; no entra en la huella) |
| 39 | motivo: `68` respuesta no recibida / tardía, `22` sospecha de mal funcionamiento (no dispensó) |
| 90 | datos originales, N 42: MTI original (4) + STAN original (6) + fecha/hora de transmisión original (10) + adquirente (11 ceros) + reenviador (11 ceros) |
| 64 | MAC |

Sin PAN en claro hacia el emisor (se tokeniza igual que el 0200) y sin PIN block. `0421` es la repetición (SAF). La
respuesta es `0430` con eco y `39=00`.

Consecuencias de usar el mismo STAN que la original:
- Clave del reverso: `(terminal, stan, fecha_local, "0420")`. Clave de la original: la misma con `"0200"`.
- La **huella** del reverso se calcula como si fuera el 0200 (MTI base 0200): es igual a la de la original si y solo si
  los campos de negocio coinciden.

## Reglas del emisor (orden exacto; igual a `Switch.reverse` en Lean)
| # | Condición | Respuesta | Efecto |
|---|---|---|---|
| 0 | MAC inválido | 63 | ninguno (lo corta el gateway) |
| 1 | Clave del reverso ya procesada con la misma huella | respuesta guardada | ninguno |
| 1' | Clave del reverso ya procesada con otra huella | 94 | ninguno |
| 2 | La original **no** fue procesada | 00 | **lápida**: se registra la original con `12` y la huella del reverso; se registra el reverso |
| 3 | Original aprobada, misma huella, hold activo | 00 | journal `HOLD_RELEASE` (SYS-HOLDS −x, cliente +x), hold `RELEASED`, evento `HoldReleased` |
| 4 | Cualquier otro caso (original rechazada, huella distinta, hold ya liberado) | 00 | solo se registra el reverso (queda para conciliación) |
| 3b | Como 3, con campo 95 = d (0 < d < importe) | 00 | journal `HOLD_RELEASE` por (importe − d); el hold queda activo por d |

- Un reverso es un *advice*: se acusa siempre (00) para cortar el SAF, aunque no tenga efecto.
- **Original tardía (después de la lápida):** el 0200 encuentra su clave ya procesada → devuelve `12` sin efecto (es la
  regla de idempotencia de M1). Con otra huella → 94. **[DECISIÓN DEL AGENTE]** `12` (transacción inválida): ISO 8583
  no tiene un código específico para "reversada antes de llegar".
- El consumo diario cuenta solo holds `ACTIVE`/`CAPTURED`: un hold liberado deja de contar para el límite.

## Gateway
| Situación | Respuesta a la terminal | Reverso |
|---|---|---|
| 0200 → timeout del router (12 s) | 91 | 0420 automático, motivo 68 |
| 0200 → el router responde 91 | 91 | 0420 automático, motivo 68 |
| 0200 → 92 (sin ruta) | 92 | no (nunca llegó a un emisor) |
| 0420/0421 de la terminal con MAC válido | 0430 `00` firmado cuando el reverso quedó en el SAF | se reenvía |
| 0420 con MAC inválido | 0430 `63` sin firmar | no |
| SAF lleno (no se pudo encolar) | 0430 `96` | la terminal reintenta con su propio SAF |

Solo el gateway origina reversos; el router y el emisor nunca (ADR 0007).

## Store-and-forward
```
gateway ── 0420 (token como clave) ──▶ Kafka auth.reversals ──▶ router ── gRPC Reverse ──▶ issuer
   │ buffer en memoria si Kafka no acepta          │ sin commit hasta que el emisor acusa (backoff 0,5 s → 30 s)
   └ (reintento con backoff, métrica)              └ error permanente (INVALID_ARGUMENT) → auth.reversals.DLT
```
- **El almacenamiento es Kafka** (`acks=all`, idempotente). El router no confirma el offset hasta el acuse del emisor:
  un reverso pendiente bloquea su partición, así que los reversos de una misma tarjeta (misma clave) no se adelantan.
- Si Kafka no acepta el mensaje, el gateway lo mantiene en un buffer (máx. 10 000) y reintenta. Con `gateway.saf-dir`
  el reverso se escribe a un journal local con fsync **antes** de acusarlo, y se recupera al reiniciar.
  Sin journal (dev/tests) el buffer no sobrevive a un reinicio.
- Reintentar es seguro porque el emisor es idempotente por la clave del reverso (regla 1).

## Concurrencia
Orden de locks del reverso: fila de idempotencia del reverso → fila de la original (`INSERT ... ON CONFLICT` espera al
0200 en vuelo) → advisory lock de la cuenta → cabeza de la cadena. El 0200 toma original → cuenta → cabeza. No hay
ciclo.

## Teoremas (Lean)
- **3** `reversal_before_original`: si la original no fue procesada, después del reverso la original se rechaza con
  `12`, sin cambiar el estado, y el ledger y los holds quedan iguales que antes del reverso.
- **3b** `reversal_restores_balances`: reverso total o parcial de una original aprobada ⇒ cada cliente queda como antes de
  la original, menos lo efectivamente dispensado.
- **STIP** `advice_then_late_original_no_double_debit` y `advise_idempotent`; **PIN** `pin_blocked_no_money`.
- Se extienden 1 (suma cero), 2 (idempotencia del reverso), 5b (no negatividad) y 7 (MAC inválido) a la nueva operación.

## Criterios de aceptación → tests
| Id | Criterio | Test |
|---|---|---|
| R1 | Reverso de un retiro aprobado libera el hold y restaura el disponible; suma 0 | `ReversalTest.r1_*` |
| R2 | 0421 repetido: misma respuesta, un solo efecto | `r2_*` |
| R3 | Reverso antes que la original: lápida; la original tardía → 12 sin efecto | `r3_*` |
| R4 | Reverso de una original rechazada: 00 sin efecto | `r4_*` |
| R5 | Reverso con importe distinto al de la original: 00 sin efecto | `r5_*` |
| R6 | Mismo reverso con otra huella → 94 | `r6_*` |
| R7 | Un hold liberado deja de contar para el límite diario | `r7_*` |
| C7 | Original y reverso concurrentes en Postgres: nunca queda hold activo con reverso aplicado | `JdbcIssuerStoreIT.c7_*` |
| M2 | Java y Lean coinciden con reversos en las secuencias aleatorias | `LeanModelProperties` |
| G3–G5 | Gateway: 0420 automático en timeout y en 91, no en 92; 0420 de terminal → 0430 | `MessageProcessorTest` |
| E2E | Reverso de terminal libera el hold; emisor caído → 91 + 0420 automático que crea la lápida al volver | `SwitchEndToEndIT` |

## Advice 0120 de STIP (ADR 0025; igual a `Switch.advise` en Lean)
| # | Condicion | Respuesta | Efecto |
|---|---|---|---|
| 1 | Clave del advice ya procesada | respuesta guardada o 94 | ninguno |
| 2 | Tarjeta inexistente o importe <= 0 | 00 | solo se registra |
| 3 | Original aprobada o reversada (lapida) | 00 | ninguno (ya decidida) |
| 4 | Original no procesada | 00 | **hold forzado** + original registrada como aprobada por STIP (mismo codigo de autorizacion) |
| 5 | Original rechazada por el emisor | 00 | **hold forzado** (la red ya entrego el dinero) vinculado a la original |

Un reverso de una operacion de STIP libera el hold forzado como cualquier otro.

## Acumulado diario de STIP compartido (ADR 0027)
El limite diario de STIP por tarjeta vale para todo el router, no por instancia. La reserva es un upsert condicionado
en la base del router (`stip_daily_usage`), atomico entre instancias.

| Id | Criterio | Test |
|---|---|---|
| S1 | Con dos instancias del router sobre la misma base y reservas concurrentes, lo aprobado nunca supera el limite | `RouterStipIT.s1_*` |
| S2 | Base del router caida: STIP rechaza (91), nunca aprueba sin registrar el consumo | `RouterStipIT.s2_*`, `StandInTest` |
| S3 | Si el advice no se puede guardar, la reserva se devuelve | `RouterStipIT.s3_*` |
| S4 | Tarjetas distintas y dias distintos no comparten acumulado; el dia lo da el reloj del router | `RouterStipIT.s4_*` |
| S5 | `router_app` solo toca su tabla de acumulados | `RouterStipIT.s5_*` |

## Pendientes
- Alerta de reversos con efecto nulo por huella distinta (posible fraude o terminal defectuosa).

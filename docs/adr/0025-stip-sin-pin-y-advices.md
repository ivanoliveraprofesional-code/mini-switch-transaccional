# ADR 0025 — STIP solo sin PIN, con advice durable antes de aprobar

**Estado:** Aceptado por el humano (2026-11-26). Formaliza arquitectura §3.7 bajo la decisión de ADR 0024.

## Contexto
Con el emisor caído, la red puede aprobar en su nombre (stand-in processing) y avisarle después (advice 0120). Pero
con la verificación de PIN en el CDE contra el PVV del emisor (ADR 0024), sin emisor no hay PVV.

## Decisión
- El router aprueba en STIP **solo operaciones sin PIN** (p. ej. compras contactless de bajo monto), nunca consultas,
  con límites reducidos: por operación (`router.stip.per-transaction-limit`, 200 ARS) y por tarjeta y día
  (`router.stip.daily-limit`, 500 ARS). Un retiro con PIN y el emisor caído recibe 91 y el gateway reversa.
- El advice se guarda en Kafka (`auth.advices`, `acks=all`) **antes** de responder 00; si no se puede guardar, el STIP
  se anula (91). Nunca hay una aprobación de STIP sin registro durable.
- El forward del advice usa el mismo esquema que los reversos (reintento sin commit, DLT).
- El emisor registra un **hold forzado** (sin límite ni fondos: la red ya entregó el dinero), salvo que la original ya
  esté aprobada o reversada; si la original no llegó, queda aprobada por STIP con el mismo código de autorización y un
  0200 tardío no debita dos veces (teorema Lean `advice_then_late_original_no_double_debit`).

## Consecuencias
- La cuenta puede quedar negativa por STIP: el teorema 5b se reformuló como "disponible + exposición STIP ≥ 0" (sin
  STIP, el disponible nunca es negativo).
- El acumulado diario de STIP vive en memoria de cada instancia del router. **Resuelto por ADR 0027**: acumulado
  compartido en Postgres con reserva atomica.

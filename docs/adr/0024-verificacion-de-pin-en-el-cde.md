# ADR 0024 — Verificación de PIN en el CDE con PVV por token

**Estado:** Aceptado por el humano (2026-11-25: "propuesta A, en soluciones transaccionales es mejor la seguridad a la
rapidez"). Implementado.

## Contexto
ISO 9564 formato 0 (y también el 4) está ligado al PAN, y el emisor solo ve tokens (ADR 0009). Las alternativas están
en `docs/specs/pin-verificacion-propuestas.md`.

## Decisión
- El valor de referencia es un **Visa PVV** (4 dígitos + PVKI) calculado sobre el PAN real al emitir la tarjeta; el
  emisor lo guarda por token en `card_pin`, nunca el PIN ni el PAN.
- El emisor pide la verificación a `token-vault` (`POST /v1/pin/verify`, solo `issuer-authorizer`): el vault
  destokeniza en memoria (auditado, propósito `pin-verify`, rate limit) y el HSM verifica; vuelve un booleano.
- Regla del emisor (después de 57, antes de 61/51): bloqueada por intentos → **75**; PIN ausente o incorrecto → suma un
  intento (**55**, o 75 al tercero); correcto → resetea el contador; servicio de PIN caído → **96** (nunca se aprueba
  sin verificar). Una tarjeta sin PVV no se verifica (perfil sin PIN).
- `issuer_app` solo puede actualizar la columna `failed_tries` (privilegio por columna); el PVV lo cambia solo la
  emisión.

## Consecuencias
- Un salto HTTP más por transacción con PIN (red interna del CDE, timeout 2 s).
- El vault pasa a tener una operación de PIN: entra en el alcance de PCI PIN.
- STIP no puede aprobar operaciones con PIN (no hay PVV sin el emisor): ver ADR 0025.
- Probado: `PvvTest`, `PinControllerTest`, `PinStipPartialTest`, `JdbcIssuerStoreIT.c9`, E2E (PIN real por vault + HSM),
  y en Lean (`pin_blocked_no_money`, contador en el modelo comparado con Java).

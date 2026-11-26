# ADR 0011 — Lean 4 + tests basados en modelo

**Estado:** Aceptado por el humano (2026-11-26).

## Decisión
- Proyecto `formal/` con Lean 4.36.0 **sin Mathlib**: los teoremas de M1 solo usan `Int`, `List` y `omega` del core.
  Mathlib son varios GB de dependencias y compilación; se agrega si un teorema futuro lo necesita.
  (El diseño sugería Mathlib: el desvío quedó aceptado con este ADR.)
- Teoremas probados (22, sin `sorry`, auditados con `#print axioms`; numeración del diseño §6):
  1. `ledger_always_balanced` — el ledger suma 0 tras cualquier secuencia.
  2. `authorize_idempotent` — procesar dos veces = procesar una vez.
  5. `available_eq_ledger_minus_holds` y `available_never_negative`.
  6. `anchored_chains_equal` / `tamper_detected` — con hash inyectivo y génesis fuera de la imagen.
  7. `invalid_mac_no_effect` y 7' para reversos.
  M2: 2' y 2'' (idempotencia de reverso, advice y crédito), 3 `reversal_before_original` (lápida) y 3b
  `reversal_restores_balances` (reverso total o parcial).
  M3: 4a `token_consumed_at_most_once`, 4b `exactly_one_final`, 4c `every_session_closes` (`Switch/Qr.lean`).
  M5: 8a `capture_idempotent`, 8b `capture_never_changes_clients`, 8c `reverse_without_hold_no_money`.
- El modelo es ejecutable (`switch-model`): `LeanModelProperties` (emisor) y `QrLeanModelProperties` (QR) generan
  secuencias con jqwik (pocos STAN para
  forzar duplicados y colisiones, cuentas inexistentes, MAC inválidos) y exige igualdad exacta de respuestas,
  saldos, holds y suma con la implementación Java.

## Consecuencias
- El test basado en modelo verifica la lógica del dominio (store en memoria); la semántica concurrente y de la base
  se verifica aparte contra Postgres. Un cambio en el orden de chequeos rompe el test a propósito.
- CI debe correr `lake build` antes de `mvn verify -Dlean.model.required=true`.

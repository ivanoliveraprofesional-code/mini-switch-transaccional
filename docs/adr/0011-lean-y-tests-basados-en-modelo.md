# ADR 0011 — Lean 4 + tests basados en modelo

**Estado:** Propuesto (borrador del agente, 2026-11-25)

## Decisión
- Proyecto `formal/` con Lean 4.36.0 **sin Mathlib**: los teoremas de M1 solo usan `Int`, `List` y `omega` del core.
  Mathlib son varios GB de dependencias y compilación; se agrega si un teorema futuro lo necesita.
  (El diseño sugiere "proyecto Lean con Mathlib": desvío a confirmar.)
- Teoremas probados en M1 (sin `sorry`, auditados con `#print axioms`):
  1. `ledger_always_balanced` — el ledger suma 0 tras cualquier secuencia.
  2. `authorize_idempotent` — procesar dos veces = procesar una vez.
  5. `available_eq_ledger_minus_holds` y `available_never_negative`.
  6. `anchored_chains_equal` / `tamper_detected` — con hash inyectivo y génesis fuera de la imagen.
  7. `invalid_mac_no_effect`.
  Pendientes: 3 (reverso antes de la original, M2) y 4 (QR, M3).
- El modelo es ejecutable (`switch-model`): `LeanModelProperties` genera 300 secuencias con jqwik (pocos STAN para
  forzar duplicados y colisiones, cuentas inexistentes, MAC inválidos) y exige igualdad exacta de respuestas,
  saldos, holds y suma con la implementación Java.

## Consecuencias
- El test basado en modelo verifica la lógica del dominio (store en memoria); la semántica concurrente y de la base
  se verifica aparte contra Postgres. Un cambio en el orden de chequeos rompe el test a propósito.
- CI debe correr `lake build` antes de `mvn verify -Dlean.model.required=true`.

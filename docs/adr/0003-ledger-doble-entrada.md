# ADR 0003 — Ledger de doble entrada inmutable en PostgreSQL

**Estado:** Propuesto (borrador del agente, 2026-11-25)

## Decisión
- `ledger_journal` + `ledger_entry` (importe con signo en unidades menores, `bigint`). Saldo = `SUM(amount)`.
- Balance garantizado en tres capas independientes: constructor de `Journal` (Java), **constraint trigger diferido**
  que verifica al commit que cada journal tenga ≥ 2 asientos y sume 0, y el teorema 1 en Lean.
- Append-only en dos capas: triggers `BEFORE UPDATE/DELETE/TRUNCATE` (aplican incluso al owner) y permisos
  (`issuer_app` solo SELECT/INSERT). Un superusuario puede desactivar triggers: eso lo detecta la cadena (ADR 0004).
- Holds como asientos contra la cuenta transitoria `SYS-HOLDS`: el disponible es directamente la suma de la cuenta
  del cliente; saldo contable = disponible + holds activos (teorema 5a).

## Consecuencias
- El saldo se calcula con un `SUM` por cuenta (índice por `account_id`). Suficiente para M1; para 500 TPS con
  historia larga hará falta una proyección/snapshot (medir en M4, posible ADR).
- La tabla `hold` y `processed_message` sí se actualizan: son estado operativo, no evidencia contable.

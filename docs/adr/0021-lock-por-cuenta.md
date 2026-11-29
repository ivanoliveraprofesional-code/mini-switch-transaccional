# ADR 0021 — Lock por cuenta con advisory locks (en lugar de SERIALIZABLE)

**Estado:** Aceptado por el humano (2026-11-26).

## Contexto
El diseño pide "aislamiento serializable donde hay write skew (límites diarios)". Dos retiros concurrentes de la
misma cuenta leen el mismo saldo y el mismo consumo diario y ambos podrían aprobarse (write skew, DDIA cap. 7).

Primer intento: `SELECT ... FOR UPDATE` sobre `account`. Falló en el test de integración porque **exige privilegio
UPDATE** sobre la tabla, y `issuer_app` no lo tiene por mínimo privilegio (§7.5). Otorgarlo permitiría a la
aplicación cambiar límites o estados de cuenta.

## Decisión
READ COMMITTED + `pg_advisory_xact_lock(hashtextextended(account_id, 0))` antes de leer saldo y consumo, y relectura
de la cuenta después del lock. Es "materializar el conflicto": serializa solo las autorizaciones de una misma cuenta.

## Por qué no SERIALIZABLE
Todas las escrituras del ledger ya pasan por la fila de la cabeza de la cadena (ADR 0004). Con SSI, las transacciones
concurrentes abortarían con frecuencia (40001) y habría que reintentar toda la autorización; el lock explícito da el
mismo resultado sin aborts.

## Consecuencias
- No requiere ningún privilegio sobre tablas. Una colisión de hash entre cuentas solo agrega serialización.
- Probado: 40 retiros concurrentes sobre una cuenta aprueban exactamente lo que permiten el límite y el saldo
  (`JdbcIssuerStoreIT.c3`).
- Orden de locks fijo (idempotencia → cuenta → cabeza) para evitar deadlocks. Desde ADR 0033 la "cabeza" es la de la
  cadena de la cuenta (16 cadenas): mismo lugar en el orden.

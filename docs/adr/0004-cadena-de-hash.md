# ADR 0004 — Ledger encadenado por hash con anclas externas

**Estado:** Aceptado por el humano (2026-11-26). Implementado: cadena, verificador y anclas externas (M5: tabla append-only en la base de conciliacion y trailer del archivo de clearing). Pendiente: copia del archivo en almacenamiento con object lock.

## Decisión
- `entry_hash = SHA-256(bytes(prev_hash) ‖ UTF-8(canonical_v1(seq, journal)))`, génesis = 64 ceros.
- `canonical_v1` es un formato propio, versionado y sin dependencias (no JSON): `v1|seq|id|tipo|ref|fecha|createdAt|cuenta:importe;...`
  con escape de separadores. Cambiarlo exige `v2`, nunca editar `v1`.
- `createdAt` truncado a microsegundos y persistido como `OffsetDateTime` UTC: el hash depende de un round-trip exacto
  con Postgres, y `java.sql.Timestamp` depende de la zona horaria de la JVM (cambio preventivo, ver agent-log).
- La fila `ledger_chain_head` es el punto de serialización global de escrituras del ledger.
- `ChainVerifier` recorre por seq y detecta modificación, inserción, borrado y reordenamiento, y compara la cabeza
  contra el ancla externa. Teorema 6 en Lean (hash modelado como inyectivo).

## Consecuencias
- **Resuelto por ADR 0033** (M4 midió 6 TPS por este lock): 16 cadenas v2 con raíz Merkle; esta cadena quedó como v1.
- Throughput limitado por el lock de la cabeza: medir a 500 TPS (M4); si no alcanza, particionar por shard y anclar
  una raíz Merkle (ya previsto en el diseño).
- `JdbcIssuerStoreIT.c6` demuestra que una manipulación **balanceada** con superusuario no se ve en la suma pero sí
  en la cadena.

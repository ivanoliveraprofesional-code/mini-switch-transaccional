# ADR 0033 — Cadena de hash particionada (formato v2) con raíz Merkle

**Estado:** Aceptado (2026-11-28). El humano eligió particionar la cadena cuando la carga de M4 midió el techo y lo
aprobó con la condición de que solo acelere sin habilitar duplicados: la idempotencia (PK de `processed_message`), el
lock por cuenta y el orden de ADR 0021 no cambian, y todos los journals de una cuenta van a la misma cadena. Amplía ADR 0004 (cadena de hash) y ADR 0021 (orden de locks).

## Contexto
ADR 0004 dejó una sola cadena global: cada journal toma `ledger_chain_head FOR UPDATE` y lo retiene hasta el commit.
La carga de M4 (spec `M4-caos-y-carga.md`) midió el techo: 6 TPS con 196 timeouts esperando ese lock, porque cada
commit espera un `fdatasync` (61 ms en el disco de Docker de esta máquina, ~16 por segundo) y todos los commits del
switch hacen fila detrás de uno. ADR 0004 ya preveía la salida: "si no alcanza, particionar por shard y anclar".

## Decisión
1. **16 cadenas** (`ledger_chain_shard`, una fila por cadena con su cabeza). Un journal va a la cadena
   `SHA-256(clave)[0..1] mod 16`, con clave = su primera cuenta de cliente (todos los journals de una cuenta en la
   misma cadena: su orden se mantiene) o, si solo tiene cuentas de sistema (captura), su referencia.
2. **Formato canónico v2**: `entry_hash = SHA-256(prev_hash ‖ "v2|cadena|seq_de_la_cadena|journal…")`. El v1 no
   se toca (CLAUDE.md): los journals existentes siguen siendo la cadena v1, congelada.
3. **Continuidad**: el génesis de cada cadena v2 es la cabeza final de v1; la historia sigue encadenada sin corte.
4. **Lock**: un journal toma solo la fila de su cadena (`FOR UPDATE`), en el mismo lugar del orden de ADR 0021
   (fila de idempotencia → cuenta → **cabeza de su cadena**). Commits de cadenas distintas corren en paralelo y
   Postgres los agrupa en un solo `fsync` (group commit).
5. **`seq` global** sale de una secuencia (sin lock): ordena y numera, pero no entra en el hash v2. Dentro de una
   cadena, `chain_seq` es contiguo; la secuencia global puede tener huecos.
6. **Verificación** (conciliación y verificador de invariantes): la cadena v1 desde el génesis y cada cadena v2 desde
   la cabeza v1, en orden de `chain_seq`. Anclas: la cabeza de cada cadena (`ledger_anchor` con `chain`) y, en el
   archivo de clearing, la **raíz Merkle** (SHA-256 binario) de las 16 cabezas en orden.
7. **Formal**: el teorema 6 se generaliza a cadenas particionadas (cada cadena anclada es única; tocar cualquier
   cadena se detecta) y se agrega la inyectividad de la raíz Merkle (raíces iguales ⇒ cabezas iguales).

## Alternativas descartadas
- *Sellado asíncrono* (journal sin hash, un proceso encadena por lotes): rinde más, pero deja asientos sin encadenar
  durante segundos y debilita la garantía que usan los teoremas y la conciliación (humano, 2026-11-28).
- *`synchronous_commit = off`*: un commit acusado podría perderse en un corte de luz; con dinero, no.
- *Particionar por terminal o por día*: los journals de una cuenta quedarían en cadenas distintas y su orden solo
  sería reconstruible por tiempo.

## Consecuencias
- El techo pasa de 1/fsync a ~16/fsync (más el group commit): sigue dependiendo del disco, en otra escala.
- Cambiar la cantidad de cadenas es un ADR y un formato nuevo (la cadena de cada journal es parte de su hash).
- La conciliación verifica 17 cadenas (v1 + 16) en lugar de una; el costo es el mismo (cada journal una vez).

# ADR 0026 — QR: sin confirmación no se libera ni se acredita dinero

- Estado: Aceptado por el humano (2026-11-26)
- Contexto: M3. El diseño lista `CREATED → SCANNED → AUTHORIZED → DISPENSED | EXPIRED | REVERSED`.

## Contexto
Una extracción QR AUTHORIZED tiene un hold. Si la terminal nunca confirma (corte de red, reinicio), hay dos lecturas
posibles: no dispensó (hay que liberar) o dispensó y se perdió la confirmación (el cliente ya tiene el efectivo).
Liberar por timeout es cómodo para el cliente, pero si la terminal sí dispensó el banco pierde ese dinero. Lo mismo al
revés en un depósito: acreditar un conteo que nadie verificó crea dinero que quizás no existe.

## Decisión
- El barrido por TTL (`expire`) solo cierra sesiones **sin efecto económico**: CREATED y SCANNED → EXPIRED.
- AUTHORIZED y PENDING_VERIFICATION esperan una decisión con evidencia: la de la terminal (`dispense`, `count`) o la
  de la conciliación contra el journal y el arqueo de la terminal (M5): `dispensed`/`notDispensed`,
  `verify`/`reject`. Mientras tanto el hold sigue vigente (el cliente no puede gastar dos veces ese dinero).
- Un resultado incierto del emisor en el momento de autorizar sí se compensa de inmediato (REVERSED + 0420): ahí la
  terminal todavía no dispensó nada.
- El crédito de un depósito es por el importe **verificado**, no el declarado ni el contado por la terminal.

## Consecuencias
- "Toda sesión termina en exactamente un estado final" pasa a ser: toda sesión alcanzable queda final después del
  barrido y la decisión de la terminal o la conciliación (teorema 4c, `every_session_closes`); y un estado final
  nunca cambia (4b).
- M5 tiene que cerrar las sesiones abiertas de cada día (conciliación con terminales). Las que queden abiertas son
  excepciones visibles en el dashboard, no dinero liberado en silencio.
- Seguridad antes que comodidad: el cliente puede ver un hold hasta la conciliación del día.

# ADR 0027 — Acumulado diario de STIP compartido entre instancias del router (Postgres)

**Estado:** Aceptado por el humano (2026-11-28; ya implementado y verificado: `RouterStipIT`). Propuesto por el agente el 2026-11-26. Completa el pendiente de ADR 0025.

## Contexto
El límite diario de STIP por tarjeta (ADR 0025) es un control de riesgo (arquitectura §3.7 y §7.9): con el emisor
caído, la red entrega dinero que el emisor todavía no autorizó. Hasta acá el acumulado vivía en memoria de cada
instancia del router, así que con N instancias el límite efectivo era N × el límite, y un reinicio lo ponía en cero.
La arquitectura (§3.9) reserva Redis para estado **no crítico**; esto es crítico.

## Decisión
1. **Base Postgres propia del router** (`router`), con una tabla `stip_daily_usage (pan_token, business_date,
   used_minor)` y clave primaria `(pan_token, business_date)`. Solo tokens, nunca PAN.
2. **Reserva atómica en un solo statement**, válida con cualquier número de instancias:
   `INSERT ... ON CONFLICT (pan_token, business_date) DO UPDATE SET used_minor = used_minor + importe
   WHERE used_minor + importe <= limite RETURNING used_minor`. Si no vuelve fila, la reserva no entra en el límite.
   El lock de fila del upsert serializa las reservas concurrentes de la misma tarjeta; tarjetas distintas no se
   bloquean entre sí. Un `CHECK (used_minor >= 0)` impide un acumulado negativo.
3. **Falla cerrada**: si la base del router no responde, STIP rechaza (91, y el gateway reversa). Nunca se aprueba
   sin poder registrar el consumo. El camino normal de autorización (emisor arriba) no toca esta base.
4. **Deshacer** (el advice no se pudo guardar): se descuenta lo reservado (`GREATEST(0, ...)`). Si eso también
   falla, el importe queda consumido: error del lado conservador.
5. **Mínimo privilegio**: `router_app` solo tiene SELECT, INSERT, UPDATE y DELETE sobre esa tabla; Flyway migra con el
   owner. Purga diaria de los días con más de 7 días de antigüedad.
6. **Desarrollo y tests**: `router.stip.shared-counter=false` usa el acumulado en memoria, con un WARN en el arranque.
   El valor por defecto es `true`: sin base configurada, el router no arranca.

## Alternativas descartadas
- *Redis con INCRBY*: rápido, pero la arquitectura lo reserva para estado no crítico y no es durable por defecto.
- *Dividir el límite por la cantidad de instancias*: la cantidad cambia con el escalado y deja límites inútiles.
- *Acumular por Kafka*: consistencia eventual; en la ventana de propagación se puede superar el límite.
- *Preguntarle al emisor*: justamente es el que está caído.

## Consecuencias
- Una dependencia más del router, pero solo para STIP: si se cae junto con el emisor, no hay STIP (91).
- Latencia de STIP: un round trip a Postgres por aprobación (milisegundos, frente a los 8 s que ya se esperó).
- `RouterStipIT` prueba con dos "instancias" del router sobre la misma base que el total aprobado nunca supera el
  límite, con reservas concurrentes.

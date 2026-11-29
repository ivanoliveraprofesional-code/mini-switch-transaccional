# M4 — Caos y carga

> Estado: **en implementación** (2026-11-28). Decisiones del humano (2026-11-28): generador de carga Java propio; la etapa de
> carga pasa por invariantes y reporta TPS/latencia contra la meta sin cortar; caos y carga son etapas aparte del
> pipeline; la caché de tokens del gateway se implementa en M4; el caos corre sobre el Compose. Lo demás:
> **[DECISIÓN DEL AGENTE]** (ADR 0031, 0032).
> Diseño: `proyecto-mini-switch-transaccional.md` §7, `arquitectura-punta-a-punta.md` §8.

## Alcance
Probar que **ninguna falla de infraestructura rompe un invariante de dinero** y medir cuánto aguanta el switch.
Cada escenario de caos termina con el mismo verificador de invariantes. Fuera de alcance: caos sobre el clúster de
Kafka (es de un nodo), fallas de disco del host y la red entre terminal y gateway (ya cubierta por los tests del
SAF y de la cuarentena).

## Verificador de invariantes (después de cada escenario y de la carga)
| Id | Invariante | Cómo |
|---|---|---|
| I1 | El ledger suma 0 | `SUM(amount_minor)` de todo `ledger_entry` |
| I2 | La cadena de hash es válida desde el génesis | `ChainVerifier` de `ledger-core` |
| I3 | Sin doble efecto: un `processed_message` por clave y a lo sumo un hold por original aprobada | consultas sobre las tablas del emisor |
| I4 | Nada queda retenido de más: toda autorización a la que la terminal recibió 91 termina con su hold liberado una vez drenado el SAF | cruce de las respuestas del escenario con `hold` |
| I5 | Todo lo publicado en el outbox llegó a `ledger.events` (sin pérdida, duplicados posibles y deduplicables por `event-id`) | `outbox_event` vs lo consumido |
| I6 | La conciliación del día no reporta diferencias de dinero que el escenario no haya provocado a propósito | `ReconController` / `clearing_run` |

## Escenarios de caos (Toxiproxy sobre el Compose: `deploy/compose/caos.yaml`, `tools/chaos-runner`)
| Id | Falla | Comportamiento esperado |
|---|---|---|
| C1 | 10 s de latencia entre router y emisor | el router corta a los 8 s: sin PIN y dentro de los límites, STIP con advice; con PIN, 91 y el gateway reversa. Al volver, el advice y el reverso se aplican una sola vez. I1–I4 |
| C2 | La conexión router → emisor se corta **después** de que el emisor procesó (respuesta perdida) | la terminal reintenta con el mismo STAN y recibe la respuesta guardada; el emisor no duplica (teorema 2). I1–I3 |
| C3 | Kafka caído 60 s | el gateway responde 91 o 96 sin efecto; el outbox del emisor acumula y drena sin pérdida al volver; los reversos del SAF durable se entregan. I1–I5 |
| C4 | El emisor se reinicia en medio de la corrida de clearing (captura lenta por el proxy) | la corrida se repite y ningún hold se captura dos veces (captura idempotente). I1–I3, I6 |
| C5 | Vault caído | tarjetas tokenizadas en los últimos minutos y sin PIN: se autorizan con la caché del gateway (ADR 0032); tarjeta nueva o con PIN: 96 (nunca se aprueba sin verificar). I1–I3 |
| C6 | Postgres del emisor con 5 s de latencia y luego caído | el emisor no responde a tiempo: STIP o 91 + reverso; al volver, sin doble efecto. I1–I4 |
| C7 | El gateway se reinicia con reversos pendientes en el SAF | se recuperan del journal al arrancar y se entregan. I4 |

## Carga
- `tools/load-generator`: N terminales simuladas en paralelo (virtual threads) con la misma pila que el simulador
  (TLS 1.3 con certificado de terminal, framing, MAC, PIN block), mezcla de operaciones configurable (retiros con y
  sin PIN, consultas, rechazos esperables), rampa y duración.
- Corre contra el **Compose** (imágenes reales, warm-up, healthchecks): `scripts/pipeline.sh carga`.
- Reporte `target/pipeline/carga.json` y resumen: TPS sostenido, p50/p95/p99/máx de la autorización vista por la
  terminal, códigos de respuesta, errores, y la meta del diseño (500 TPS, p99 < 300 ms) al lado.
- Dos fases (decisión del humano tras medir 25,5 TPS de techo con algunos 96 por saturación): **regresión** a un ritmo
  fijo por debajo del techo (30 terminales a 15 TPS) y **saturación** sin ritmo (50 terminales) que solo reporta.
- **Pasa** si: I1–I6 se cumplen después de las dos fases y la regresión no tiene respuestas inesperadas (91/96 sin
  falla inyectada, timeouts de la terminal) por encima del 0,1 %. La meta de TPS/latencia se reporta, no corta.

## Caché de tokens del gateway (ADR 0032)
- Solo se consulta si el vault no responde. Clave = HMAC-SHA256(clave efímera, PAN), valor = token: el PAN no se
  guarda en ninguna forma reversible. La clave se genera al arrancar y no sale de la memoria.
- TTL 10 min, tope de entradas (LRU), métrica `switch_gateway_token_cache_total{outcome}`.
- Con el vault caído el PIN tampoco se puede verificar (lo hace el vault): solo ayuda a operaciones sin PIN.

## Criterios de aceptación → tests
| Id | Criterio | Test |
|---|---|---|
| A1 | Cada escenario C1–C7 deja verdaderos los invariantes que le corresponden (I4 en su forma fuerte: los holds activos de la terminal son exactamente los de lo que recibió 00) | `ChaosRunner` (etapa `caos`) |
| A2 | El verificador detecta una violación de cada invariante (no da verde siempre) | `InvariantCheckerIT` |
| A3 | La caché resuelve un token reciente con el vault caído, no resuelve uno vencido ni uno nunca visto, y no guarda el PAN | `TokenCacheTest`, `C5` |
| A4 | La carga mide y reporta, y falla si se rompe un invariante o hay errores inesperados | `scripts/pipeline.sh carga` |

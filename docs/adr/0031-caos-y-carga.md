# ADR 0031 — Caos con Testcontainers + Toxiproxy, carga contra el Compose

**Estado:** Propuesto (borrador del agente, 2026-11-28). Spec: `docs/specs/M4-caos-y-carga.md`.

## Contexto
El diseño pone el caos y la carga en el Compose con Toxiproxy (§7, §8, §10 "nightly"). Con mTLS en todo el tráfico
(ADR 0018) Toxiproxy es un proxy TCP por el que pasa el TLS: el cliente se conecta al nombre del proxy y la
verificación del certificado del servidor (DNS SAN = nombre del servicio) falla. En el Compose habría que emitir
certificados con el nombre del proxy o apagar la verificación de nombre, y lo segundo es justo lo que no se hace.
Además cada escenario necesita reiniciar piezas, inyectar fallas en un momento preciso y leer las bases para los
invariantes: en el Compose eso es lento (disco mecánico) y difícil de hacer determinista.

Humano (2026-11-28): generador de carga propio en Java; la carga pasa por invariantes y reporta la meta; caos y
carga como etapas aparte del pipeline.

## Decisión
1. **Caos en `e2e-tests` con Testcontainers + Toxiproxy** (`*ChaosIT`, etapa `caos`): los servicios en el mismo
   proceso que el test, como los E2E actuales, con Kafka y Postgres reales con TLS, y un `ToxiproxyContainer` en cada
   tramo que el escenario rompe. Todo se conecta por `localhost`, que está en los certificados de la PKI de test: el
   mTLS sigue verificándose entero. Reiniciar un servicio es cerrar y volver a abrir su contexto; la falla se inyecta
   en el punto exacto del escenario.
2. **Carga contra el Compose** (etapa `carga`): ahí sí importan las imágenes reales, el warm-up, los límites de
   memoria y el disco; no hace falta proxy. Generador propio (`tools/load-generator`) que reusa la pila del simulador.
3. **Un solo verificador de invariantes** (I1–I6) para caos y carga, que lee las bases con roles de solo lectura.
4. **Etapas aparte**: `scripts/pipeline.sh caos carga`; la corrida completa antes de un merge no las incluye salvo
   que el cambio toque resiliencia o rendimiento (lo marca el humano o el agente en el pedido).
5. **Criterio de la carga**: invariantes + tasa de errores inesperados; TPS y p99 se reportan contra la meta (500 TPS,
   p99 < 300 ms) sin cortar.

## Alternativas descartadas
- *Caos en el Compose*: lo que pide el diseño, pero obliga a certificados con el nombre del proxy (o a romper la
  verificación) y a orquestar reinicios con `docker` desde el test; más lento y menos determinista. Se puede sumar
  después para un escenario puntual de "imagen real".
- *k6 / Gatling*: no hablan ISO 8583 con mTLS y MAC por terminal sin una extensión propia (decisión del humano).
- *Caos y carga en cada merge*: subiría la corrida completa bastante; la mayoría de los cambios no tocan resiliencia.

## Consecuencias
- El caos no prueba las imágenes ni el Compose; eso lo siguen cubriendo `dast` y la carga.
- La carga en esta máquina mide sobre todo el disco: el número sirve para comparar corridas en la misma máquina, no
  como capacidad de producción. Si la cabeza de la cadena de hash resulta el cuello de botella, ADR nuevo
  (particionar + raíz Merkle, ADR 0004).

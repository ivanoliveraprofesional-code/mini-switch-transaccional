# ADR 0031 — Caos y carga sobre el Compose, con un verificador de invariantes

**Estado:** Aceptado (2026-11-28). El humano decidió: generador de carga Java propio; la carga pasa por invariantes y
reporta la meta sin cortar; caos y carga como etapas aparte; y el caos **en el Compose** "si es lo más sencillo y
ordenado a largo plazo" (lo es: ver Contexto). Spec: `docs/specs/M4-caos-y-carga.md`.

## Contexto
El diseño pone el caos y la carga en el Compose con Toxiproxy (§7, §8, §10). Un primer borrador los llevaba a
Testcontainers porque Toxiproxy es un proxy TCP por el que pasa el TLS: el cliente se conecta al nombre del proxy y la
verificación del certificado del servidor (DNS SAN = nombre del servicio) fallaba. Pero en Testcontainers la
configuración de cada servicio (URLs, bases, Kafka, TLS, timeouts) se repite en Java y hay que mantenerla a la par del
Compose; con el tiempo diverge y se prueba algo distinto de lo que se entrega. En el Compose la configuración vive en
un solo lugar y se prueban las imágenes reales.

## Decisión
1. **Caos sobre el Compose**: `deploy/compose/caos.yaml` se superpone al Compose normal y agrega un Toxiproxy con
   alias `<servicio>-caos` en la red de cada tramo (router y conciliación → emisor, emisor → su Postgres, gateway y
   emisor → vault, y una entrada alternativa de terminales en `127.0.0.1:18583`); los clientes apuntan a esos alias.
   Los certificados **de desarrollo** llevan también el nombre `-caos` (`scripts/dev-pki.sh`): el mTLS y
   `verify-full` se verifican enteros. Kafka se cae con `docker pause`; los reinicios son `docker stop/start/restart`.
2. **Escenarios en `tools/chaos-runner`** (C1–C7): terminales por mTLS desde el host, fallas por la API de Toxiproxy
   (`127.0.0.1:8474`), y al final de cada uno el verificador de invariantes sobre la base del emisor (publicada en
   localhost para el demo). Cada escenario usa su terminal `CAOS000n` y deja sanas las fallas.
3. **Carga sobre el Compose** (`tools/load-generator`, `scripts/carga.sh`): misma pila del simulador, conciliación
   del día por la API y el mismo verificador.
4. **Un solo verificador de invariantes** (`tools/invariant-checker`, I1–I6), con I4 en forma fuerte para el caos:
   los holds activos de la terminal son exactamente los de las operaciones que recibieron 00.
5. **Etapas aparte**: `scripts/pipeline.sh caos carga`; la corrida completa antes de un merge no las incluye salvo
   que el cambio toque resiliencia o rendimiento. Las tres etapas que usan el Compose (`dast`, `caos`, `carga`) van
   en fila; `caos` lo levanta desde cero (resultados repetibles: el acumulado de STIP del día arranca en 0).
6. **Criterio de la carga**: invariantes + errores inesperados ≤ 0,1 %; TPS y p99 se reportan contra la meta (500 TPS,
   p99 < 300 ms) sin cortar.

## Alternativas descartadas
- *Caos en Testcontainers*: más rápido y determinista, pero duplica la configuración de los servicios en el test.
- *Apagar la verificación de nombre en el modo caos*: rompería justo lo que se quiere probar (el mTLS real).
- *k6 / Gatling*: no hablan ISO 8583 con mTLS y MAC por terminal sin una extensión propia (decisión del humano).
- *Caos y carga en cada merge*: subiría bastante la corrida completa; la mayoría de los cambios no tocan resiliencia.

## Consecuencias
- En el modo caos el proxy entra a las redes `cde` y `pin`, que en el Compose normal no tienen nada ajeno: el overlay
  es solo para pruebas y nunca se usa en el Compose de la demo.
- En el disco mecánico los escenarios son lentos (cada uno espera deadlines reales de 8–30 s y el Compose se levanta
  desde cero) y los tiempos varían; los escenarios esperan resultados, no tiempos exactos.
- La carga en esta máquina mide sobre todo el disco: el número sirve para comparar corridas en la misma máquina. Si la
  cabeza de la cadena de hash resulta el cuello de botella, ADR nuevo (particionar + raíz Merkle, ADR 0004).

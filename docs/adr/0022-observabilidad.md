# ADR 0022 — Observabilidad: OpenTelemetry + logs JSON ECS + Prometheus

**Estado:** Aceptado por el humano (2026-11-26).

## Contexto
Se necesita seguir una transacción a través de cinco saltos (TCP, HTTP, Kafka, gRPC, Postgres) y alimentar un
dashboard con detalle de negocio (códigos de respuesta, volumen, latencias) y de seguridad (MAC inválidos,
destokenizaciones). Los logs eran texto plano y gateway, router e issuer no exponían ningún puerto HTTP, así que no
tenían ni health ni métricas.

## Decisión
- **Trazas:** Micrometer Observation + puente OpenTelemetry, propagación W3C (`traceparent` + `baggage`), export
  OTLP/HTTP a un colector. El RRN viaja como baggage y se vuelca al MDC de cada servicio.
- **Logs:** encoder propio `PanSafeJsonEncoder` (una línea JSON, nombres ECS) en vez de un encoder genérico, porque el
  enmascarado de PAN tiene que aplicarse a **todo** valor (mensaje, MDC, key-values, stack trace) y es la última
  defensa de la invariante 4. Sin dependencias nuevas en `switch-common`.
- **Métricas:** Prometheus (pull) en un puerto de gestión separado (8081), con histogramas para los timers del switch.
- **Una librería común** (`switch-observability`) con los defaults de menor precedencia: los servicios no repiten
  configuración y cualquier variable de entorno los pisa.

## Alternativas descartadas
- *Agente Java de OpenTelemetry* (auto-instrumentación): más cobertura gratis, pero agrega un `-javaagent` de ~20 MB
  que instrumenta todo (incluidos argumentos de llamadas), con riesgo de capturar PAN en atributos. Se prefiere
  instrumentación explícita con atributos elegidos a mano.
- *Structured logging nativo de Spring Boot (ECS/Logstash)*: no permite enmascarar todos los campos sin reescribir el
  formatter.
- *Métricas por OTLP push*: posible (`management.otlp.metrics.export.*`), pero Prometheus pull da `up` gratis y no
  depende del colector para alertar.

## Consecuencias
- Cada servicio tiene un Tomcat chico en 8081 (≈10 MB de heap) solo para gestión.
- Los tags de métricas se limitan a baja cardinalidad; RRN/terminal/STAN solo en trazas.
- ~~Falta enlazar la traza del evento del outbox con la autorización original~~: resuelto (spec preparacion-m4): el
  contexto W3C se guarda con el evento (`outbox_event.trace_context`, lista cerrada de campos) y el relay publica en
  un span hijo.

## Ampliación (2026-11-28, spec preparacion-m4)
- **Warm-up antes de estar listo**: `WarmUp` + `WarmUpRunner` en `switch-observability` (un `ApplicationRunner`:
  corre después de liveness `CORRECT` y antes de readiness `ACCEPTING_TRAFFIC`), con presupuesto total y métrica
  `switch_warmup_seconds{task,outcome}`. Nunca impide arrancar. El HEALTHCHECK de las imágenes mira readiness.
- **Reversos sin efecto con causa**: tag `cause` en `switch_issuer_reversal_seconds` y alerta
  `ReversalFingerprintMismatch`.

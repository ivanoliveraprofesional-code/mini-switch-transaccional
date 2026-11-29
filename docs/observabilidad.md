# Observabilidad

Tres señales, correlacionadas por `trace.id` y `rrn`: **logs JSON**, **trazas OpenTelemetry** y **métricas Prometheus**.
Todo lo común vive en `libs/switch-observability` (auto-configuración) y en `libs/switch-common` (encoder de logs);
cada servicio solo agrega la dependencia. Decisión: [ADR 0022](adr/0022-observabilidad.md).

```mermaid
flowchart LR
    subgraph SVC["cada servicio"]
        L["logs JSON (stdout)"]
        T["trazas OTLP/HTTP"]
        M["/actuator/prometheus :8081"]
    end
    L --> LOKI[(Loki)]
    T --> COL["OTel Collector"] --> TEMPO[(Tempo)]
    M --> PROM[(Prometheus)] --> AL["alerts.yml"]
    LOKI & TEMPO & PROM --> GRAF["Grafana: dashboards/mini-switch.json"]
```

## Cómo se sigue una transacción

1. El gateway abre el span raíz `switch.gateway.message` y pone el **RRN como baggage W3C**.
2. `traceparent` y `baggage` viajan en los headers de **Kafka** (`auth.requests` / `auth.responses`), en la metadata
   **gRPC** (router → issuer) y en **HTTP** (gateway → token-vault).
3. Cada servicio tiene `traceId`, `spanId` y `rrn` en el MDC, y por lo tanto en **cada línea de log**.
4. En Grafana: buscar por RRN en el panel de logs → clic en `trace.id` → traza completa en Tempo.

`SwitchEndToEndIT.unaTransaccionSeSigueEnLosLogsDeTodosLosServiciosPorTraceIdYRrn` verifica que gateway, router e
issuer loguean con el mismo `rrn` y un único `trace.id`.

## Logs

Una línea JSON por evento, nombres ECS. Ejemplo real (del test E2E):

```json
{"@timestamp":"2026-11-25T15:55:00.341Z","log.level":"INFO","service.name":"switch-router","service.version":"0.1.0-SNAPSHOT",
 "trace.id":"00e5b7140b1471558135858fda7e0b6b","span.id":"27c3d6d4e8f4a8b6","rrn":"632912000141",
 "log.logger":"dev.miniswitch.router.routing.RouterService","process.thread.name":"kafka-1",
 "message":"rrn=632912000141 emisor=issuer-a tabla=e2e-1 -> 00"}
```

| Campo | Origen |
|---|---|
| `@timestamp`, `log.level`, `log.logger`, `process.thread.name`, `message` | evento de logback |
| `service.name` / `service.version` / `service.environment` | `spring.application.name`, `SERVICE_VERSION`, `DEPLOY_ENV` |
| `trace.id`, `span.id` | Micrometer Tracing (MDC) |
| `rrn` y demás MDC | MDC / baggage |
| claves propias (`response_code`, `mti`, ...) | key-values de SLF4J: `log.atInfo().addKeyValue("k", v)` |
| `error.type`, `error.message`, `error.stack_trace` | excepción |

- **Todo valor pasa por `PanMasker`** (mensaje, MDC, key-values, excepción). Es la última defensa: el código igual
  nunca loguea PAN, PIN ni claves.
- Salida asíncrona (`AsyncAppender`, cola 8192, sin descarte) para no bloquear la autorización en E/S.
- Perfil `local` (`SPRING_PROFILES_ACTIVE=local`): texto legible con `trace=` y `rrn=`.

## Trazas

| Span | Dónde | Atributos |
|---|---|---|
| `switch.gateway.message` | gateway, raíz por mensaje ISO | `mti`, `response_code`, `outcome`, `rrn`, `terminal_id`, `stan` |
| `http post` → `/v1/tokens` | gateway → token-vault | método, status |
| `auth.requests send` / `receive` | Kafka (spring-kafka) | topic, partición |
| `switch.router.route` | router | `mti`, `response_code`, `outcome` |
| `miniswitch.issuer.v1.IssuerAuthorization/Authorize` | gRPC cliente (router) y servidor (issuer) | status gRPC |
| `switch.issuer.authorization` | issuer | `transaction_type`, `response_code`, `outcome` |

Muestreo: `TRACING_SAMPLING_PROBABILITY` (default 1.0; en producción con carga, 0.1 + tail sampling en el colector).
El export se activa solo si existe `OTEL_EXPORTER_OTLP_ENDPOINT` (p. ej. `http://otel-collector:4318`).

## Métricas

Puerto de gestión **8081** (`/actuator/prometheus`, `/actuator/health/{liveness,readiness}`), separado del tráfico de
negocio. Todas llevan los tags `application` y `environment`. Timers con histograma (percentiles en Prometheus) y SLO
en 50 ms, 100 ms, 300 ms, 1 s y 5 s.

| Métrica | Servicio | Tags | Para qué |
|---|---|---|---|
| `switch_gateway_message_seconds` | gateway | `mti`, `response_code`, `outcome` | TPS, aprobación, latencia de punta a punta, 63/91/92/96; `outcome=identity_mismatch`: campo 41 distinto de la terminal del certificado |
| `switch_router_route_seconds` | router | `mti`, `response_code`, `outcome` | latencia y resultado del ruteo |
| `switch_issuer_authorization_seconds` | issuer | `transaction_type`, `response_code`, `outcome` | decisiones del emisor |
| `switch_issuer_approved_amount_minor_units` | issuer | `currency` | volumen aprobado |
| `switch_outbox_pending_events`, `switch_outbox_oldest_age_seconds` | issuer | — | Kafka caído / relay trabado |
| `switch_gateway_reversals_total` | gateway | `origin` (router_timeout / issuer_unavailable / terminal), `outcome` (queued / stored / rejected_full) | reversos originados (M2) |
| `switch_gateway_saf_pending_reversals` | gateway | — | reversos retenidos en memoria porque Kafka no los acepta |
| `switch_router_reversal_seconds` | router | `mti`, `outcome` (approved / retry / dead_letter / no_route) | reintentos del SAF hacia el emisor |
| `switch_issuer_reversal_seconds` | issuer | `effect` (released / partial / tombstone / no_effect / duplicate / collision), `cause` (fingerprint_mismatch / original_declined / hold_not_active / invalid_replacement / none) | qué hizo cada reverso y, si no tuvo efecto, por qué (alerta `ReversalFingerprintMismatch`) |
| `switch_warmup_seconds` | todos | `task`, `outcome` (ok / failed / skipped) | calentamiento antes de aceptar tráfico (spec preparacion-m4) |
| `switch_vault_detokenize_total` | token-vault | `caller` (allowlist mTLS u `other`), `outcome` | abuso: el endpoint esta cerrado (ADR 0018), todo intento es `forbidden` |
| `switch_issuer_grpc_access_total` | issuer | `method`, `identity` (o `rejected`), `outcome` | quien llama a cada RPC del emisor por mTLS; `denied` = identidad fuera de la allowlist |
| `grpc_client_seconds`, `grpc_server_seconds` | router, issuer | método, `grpc_status_code` | salud del tramo gRPC |
| `spring_kafka_template_seconds`, `spring_kafka_listener_seconds`, `kafka_consumer_fetch_manager_records_lag` | gateway, router, issuer | topic, grupo | Kafka |
| `http_server_requests_seconds`, `http_client_requests_seconds` | vault, gateway | uri, status | tramo HTTP |
| `hikaricp_connections_*`, `jvm_*`, `process_*` | todos | — | recursos |

**Regla de cardinalidad y PCI:** tags de métricas solo de baja cardinalidad. `rrn`, `terminal_id` y `stan` van solo a
trazas. **Nunca** PAN ni token, ni en métricas ni en trazas.

## Dashboard y alertas

- `observability/grafana/dashboards/mini-switch.json`: 25 paneles en 6 filas (negocio, reversos y SAF, seguridad, dependencias, JVM,
  logs). Se regenera con `node observability/grafana/gen-dashboard.mjs observability/grafana/dashboards/mini-switch.json`.
  Variables: entorno, servicio, RRN, trace.id.
- `observability/prometheus/alerts.yml`: latencia p99, caída de aprobación, picos de MAC inválido, abuso de
  destokenización, 94, emisor/vault caídos, outbox trabado, lag del router, servicio caído, SAF con reversos en
  memoria, reintentos sostenidos, reversos en la DLT, picos de reversos antes de la original y, en la wallet, el rate
  limiting por instancia (Valkey caído) y los picos de 429 (ADR 0034).
- Loki: configurar un *derived field* `trace.id` → Tempo para saltar de un log a su traza.

## Variables de entorno

| Variable | Default | Efecto |
|---|---|---|
| `OTEL_EXPORTER_OTLP_ENDPOINT` | (vacía: sin export) | colector OTLP/HTTP |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | fracción de trazas muestreadas |
| `DEPLOY_ENV` | `local` | tag `environment` y `service.environment` |
| `SERVICE_VERSION` | versión de la imagen | `service.version` |
| `MANAGEMENT_PORT` | `8081` | puerto de health y métricas |

## Pendiente
- Colector, Prometheus, Loki, Tempo y Grafana son infraestructura (Compose/Terraform): no están en este repo.

// Genera dashboards/mini-switch.json. Uso (desde observability/grafana): node gen-dashboard.mjs dashboards/mini-switch.json
import { writeFileSync } from "node:fs";

const PROM = { type: "prometheus", uid: "prometheus" };
const LOKI = { type: "loki", uid: "loki" };
const ENV = 'environment=~"$environment"';
const FIN = `mti=~"020."`;
let id = 1;
let y = 0;
const panels = [];

function row(title) {
  panels.push({ type: "row", title, id: id++, collapsed: false, gridPos: { h: 1, w: 24, x: 0, y }, panels: [] });
  y += 1;
}
function place(w, h, x) { return { h, w, x, y }; }
function target(expr, legend, refId = "A") { return { datasource: PROM, expr, legendFormat: legend, refId }; }

function stat(title, expr, unit, x, w = 6, thresholds, desc) {
  panels.push({
    type: "stat", title, id: id++, datasource: PROM, description: desc, gridPos: place(w, 4, x),
    targets: [target(expr, title)],
    options: { reduceOptions: { calcs: ["lastNotNull"], fields: "", values: false }, colorMode: "background", graphMode: "area", textMode: "value" },
    fieldConfig: { defaults: { unit, decimals: 2, thresholds: thresholds ?? { mode: "absolute", steps: [{ color: "green", value: null }] } }, overrides: [] },
  });
}
function ts(title, targets, unit, x, w = 12, h = 8, desc, stack = false) {
  panels.push({
    type: "timeseries", title, id: id++, datasource: PROM, description: desc, gridPos: place(w, h, x),
    targets: targets.map((t, i) => target(t[0], t[1], String.fromCharCode(65 + i))),
    options: { legend: { displayMode: "table", placement: "bottom", calcs: ["mean", "max", "lastNotNull"] }, tooltip: { mode: "multi", sort: "desc" } },
    fieldConfig: { defaults: { unit, custom: { drawStyle: "line", lineWidth: 1, fillOpacity: stack ? 30 : 10, stacking: { mode: stack ? "normal" : "none" }, showPoints: "never" } }, overrides: [] },
  });
}
const q = (p, metric, filter) => `histogram_quantile(${p}, sum by (le) (rate(${metric}_bucket{${filter}}[$__rate_interval])))`;
const next = (h) => { y += h; };

// ----------------------------------------------------------------- Negocio
row("Negocio (autorizaciones)");
const gw = `switch_gateway_message_seconds`;
stat("TPS financieras", `sum(rate(${gw}_count{${ENV},${FIN}}[$__rate_interval]))`, "reqps", 0, 6, null, "Mensajes 0200/0201 por segundo en el gateway");
stat("Tasa de aprobacion", `sum(rate(${gw}_count{${ENV},${FIN},outcome="approved"}[5m])) / clamp_min(sum(rate(${gw}_count{${ENV},${FIN}}[5m])), 1e-9)`, "percentunit", 6, 6,
  { mode: "absolute", steps: [{ color: "red", value: null }, { color: "orange", value: 0.8 }, { color: "green", value: 0.9 }] }, "Aprobadas / total (5 min)");
stat("p99 autorizacion (gateway)", q(0.99, gw, `${ENV},${FIN}`), "s", 12, 6,
  { mode: "absolute", steps: [{ color: "green", value: null }, { color: "orange", value: 0.2 }, { color: "red", value: 0.3 }] }, "Objetivo de diseno: p99 < 300 ms");
stat("Volumen aprobado (ultima hora, ARS)", `sum(increase(switch_issuer_approved_amount_minor_units_sum{${ENV},currency="032"}[1h])) / 100`, "currencyARS", 18, 6, null, "Suma de importes aprobados por el emisor");
next(4);
ts("Respuestas por codigo ISO (campo 39)", [[`sum by (response_code) (rate(${gw}_count{${ENV},${FIN}}[$__rate_interval]))`, "{{response_code}}"]], "reqps", 0, 12, 8,
  "00 aprobada, 51 sin fondos, 55 PIN, 61 limite, 63 MAC, 91 emisor no disponible, 92 sin ruta, 94 duplicado, 96 falla de sistema", true);
ts("Latencia de autorizacion por servicio (p50 / p95 / p99)", [
  [q(0.5, gw, `${ENV},${FIN}`), "gateway p50"], [q(0.95, gw, `${ENV},${FIN}`), "gateway p95"], [q(0.99, gw, `${ENV},${FIN}`), "gateway p99"],
  [q(0.99, "switch_router_route_seconds", ENV), "router p99"], [q(0.99, "switch_issuer_authorization_seconds", ENV), "issuer p99"],
], "s", 12, 12, 8, "La diferencia gateway - router - issuer muestra donde se va el tiempo (Kafka, red, base)");
next(8);
ts("Emisor: autorizaciones por tipo y resultado", [[`sum by (transaction_type, outcome) (rate(switch_issuer_authorization_seconds_count{${ENV}}[$__rate_interval]))`, "{{transaction_type}} / {{outcome}}"]], "reqps", 0, 12, 8);
ts("Importe aprobado por minuto (ARS)", [[`sum(rate(switch_issuer_approved_amount_minor_units_sum{${ENV}}[$__rate_interval])) * 60 / 100`, "ARS/min"]], "currencyARS", 12, 12, 8);
next(8);

// ----------------------------------------------------------------- Reversos (M2)
row("Reversos y store-and-forward (M2)");
ts("Reversos originados por el gateway", [
  [`sum by (origin, outcome) (rate(switch_gateway_reversals_total{${ENV}}[$__rate_interval]))`, "{{origin}} / {{outcome}}"],
], "reqps", 0, 8, 8, "router_timeout / issuer_unavailable = resultado incierto del 0200; terminal = 0420 de la terminal");
ts("Efecto de los reversos en el emisor", [
  [`sum by (effect) (rate(switch_issuer_reversal_seconds_count{${ENV}}[$__rate_interval]))`, "{{effect}}"],
], "reqps", 8, 8, 8, "released = hold liberado; tombstone = llego antes que la original; no_effect con datos distintos = revisar");
ts("SAF: pendientes y reintentos", [
  [`max(switch_gateway_saf_pending_reversals{${ENV}})`, "en buffer del gateway (Kafka no acepta)"],
  [`sum(rate(switch_router_reversal_seconds_count{${ENV},outcome="retry"}[$__rate_interval]))`, "reintentos router -> emisor /s"],
  [`max by (topic) (kafka_consumer_fetch_manager_records_lag{${ENV},topic="auth.reversals"})`, "lag auth.reversals"],
], "short", 16, 8, 8, "Un reverso pendiente bloquea su particion hasta que el emisor acusa (orden por tarjeta)");
next(8);

// ----------------------------------------------------------------- QR (M3)
row("QR: extraccion y deposito (M3)");
ts("Escaneos QR por resultado", [
  [`sum by (kind, state) (rate(switch_qr_scan_seconds_count{${ENV}}[$__rate_interval]))`, "{{kind}} -> {{state}}"],
], "reqps", 0, 8, 8, "authorized = hold en el emisor; declined = rechazo; reversed = sin respuesta del emisor (se compensa)");
ts("Cierre de sesiones", [
  [`sum by (state) (rate(switch_qr_dispense_seconds_count{${ENV}}[$__rate_interval]))`, "terminal: {{state}}"],
  [`sum by (state) (rate(switch_qr_reconcile_seconds_count{${ENV}}[$__rate_interval]))`, "conciliacion: {{state}}"],
  [`sum(rate(switch_qr_expired_total{${ENV}}[$__rate_interval]))`, "vencidas sin efecto"],
], "reqps", 8, 8, 8, "Sin confirmacion no se libera ni se acredita (ADR 0026): lo cierra la terminal o la conciliacion");
ts("Saga con el emisor", [
  [`sum(rate(switch_qr_issuer_commands_delivered_total{${ENV}}[$__rate_interval]))`, "reversos/creditos acusados /s"],
  [`sum by (outcome) (rate(switch_issuer_credit_seconds_count{${ENV}}[$__rate_interval]))`, "creditos 0220 en el emisor: {{outcome}}"],
], "reqps", 16, 8, 8, "El outbox de qr-service reintenta hasta que el emisor acusa; el emisor es idempotente");
next(8);

// ----------------------------------------------------------------- Clearing (M5)
row("Clearing y conciliacion (M5)");
stat("Cadena del ledger (ultima conciliacion)", `min(switch_recon_chain_valid{${ENV}})`, "short", 0, 6,
  { mode: "absolute", steps: [{ color: "red", value: null }, { color: "green", value: 1 }] },
  "1 = la cadena de hash recalculada desde el genesis verifica y las anclas coinciden");
stat("Holds capturados", `max(switch_recon_captured_holds{${ENV}})`, "short", 6, 6, undefined,
  "Ultima corrida de clearing");
ts("Excepciones de conciliacion por tipo", [
  [`sum by (kind) (switch_recon_exceptions{${ENV}})`, "{{kind}}"],
], "short", 12, 12, 8, "DISPENSADO_SIN_DEBITO = perdida; DEBITO_SIN_DISPENSADO = devolucion; STIP_SIN_COBERTURA = cobranza");
next(8);

// ----------------------------------------------------------------- Seguridad
row("Seguridad");
ts("MAC invalidos (63) y errores de PIN (55)", [
  [`sum(rate(${gw}_count{${ENV},response_code="63"}[$__rate_interval]))`, "MAC invalido (63)"],
  [`sum(rate(${gw}_count{${ENV},response_code="55"}[$__rate_interval]))`, "PIN (55)"],
  [`sum(rate(${gw}_count{${ENV},mti="unparseable"}[$__rate_interval]))`, "mensajes descartados"],
], "reqps", 0, 8, 8, "Un pico de 63 indica terminal comprometida o ataque; ver alerta MacFailuresSpike");
ts("Destokenizaciones por llamador y resultado", [[`sum by (caller, outcome) (rate(switch_vault_detokenize_total{${ENV}}[$__rate_interval]))`, "{{caller}} / {{outcome}}"]], "reqps", 8, 8, 8,
  "rate_limited u other = posible abuso (PCI DSS 10)");
ts("Duplicados con distinta huella (94)", [[`sum(rate(${gw}_count{${ENV},response_code="94"}[$__rate_interval]))`, "94"]], "reqps", 16, 8, 8,
  "Misma clave de idempotencia con otro contenido: replay o terminal con STAN mal manejado");
next(8);

// ----------------------------------------------------------------- Dependencias
row("Disponibilidad y dependencias");
ts("Fallas de dependencias vistas por la terminal", [
  [`sum(rate(${gw}_count{${ENV},response_code="91"}[$__rate_interval]))`, "91 emisor no disponible / timeout"],
  [`sum(rate(${gw}_count{${ENV},response_code="96"}[$__rate_interval]))`, "96 token-vault caido"],
  [`sum(rate(${gw}_count{${ENV},response_code="92"}[$__rate_interval]))`, "92 sin ruta"],
  [`sum(rate(${gw}_count{${ENV},outcome="error"}[$__rate_interval]))`, "errores internos"],
], "reqps", 0, 8, 8);
ts("gRPC router -> emisor", [
  [`sum by (grpc_status_code) (rate(grpc_client_seconds_count{${ENV}}[$__rate_interval]))`, "{{grpc_status_code}}"],
  [`histogram_quantile(0.99, sum by (le) (rate(grpc_client_seconds_bucket{${ENV}}[$__rate_interval])))`, "p99 (s)"],
], "short", 8, 8, 8, "DEADLINE_EXCEEDED / UNAVAILABLE = emisor lento o caido");
ts("Kafka: lag de consumidores", [[`max by (application, topic) (kafka_consumer_fetch_manager_records_lag{${ENV}})`, "{{application}} {{topic}}"]], "short", 16, 8, 8,
  "Lag creciente en auth.requests = el router no da abasto");
next(8);
ts("Outbox del emisor", [
  [`max(switch_outbox_pending_events{${ENV}})`, "pendientes"],
  [`max(switch_outbox_oldest_age_seconds{${ENV}})`, "antiguedad del mas viejo (s)"],
], "short", 0, 8, 8, "Crece si Kafka esta caido; drena al volver (sin perdida)");
ts("Pool de conexiones a Postgres", [
  [`sum by (application) (hikaricp_connections_active{${ENV}})`, "{{application}} activas"],
  [`sum by (application) (hikaricp_connections_pending{${ENV}})`, "{{application}} esperando"],
], "short", 8, 8, 8, "Conexiones esperando > 0 sostenido = pool chico o locks largos");
ts("token-vault HTTP", [
  [`sum by (uri, status) (rate(http_server_requests_seconds_count{${ENV},application="token-vault",uri!~"/actuator.*"}[$__rate_interval]))`, "{{uri}} {{status}}"],
  [`histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{${ENV},application="token-vault",uri!~"/actuator.*"}[$__rate_interval])))`, "p99 (s)"],
], "short", 16, 8, 8);
next(8);

// ----------------------------------------------------------------- JVM
row("JVM y recursos (por servicio)");
const SVC = `${ENV},application=~"$service"`;
ts("Heap usado", [[`sum by (application) (jvm_memory_used_bytes{${SVC},area="heap"})`, "{{application}}"]], "bytes", 0, 6, 7);
ts("Pausas de GC", [[`sum by (application) (rate(jvm_gc_pause_seconds_sum{${SVC}}[$__rate_interval]))`, "{{application}}"]], "s", 6, 6, 7);
ts("CPU del proceso", [[`max by (application) (process_cpu_usage{${SVC}})`, "{{application}}"]], "percentunit", 12, 6, 7);
ts("Threads vivos", [[`max by (application) (jvm_threads_live_threads{${SVC}})`, "{{application}}"]], "short", 18, 6, 7);
next(7);

// ----------------------------------------------------------------- Logs
row("Logs (JSON) y trazas");
panels.push({
  type: "logs", title: "Logs de la transaccion (filtrar por rrn o trace.id)", id: id++, datasource: LOKI, gridPos: place(24, 12, 0),
  description: "Cada linea trae trace.id: con el derived field de Loki abre la traza completa en Tempo (gateway -> Kafka -> router -> gRPC -> issuer)",
  targets: [{ datasource: LOKI, refId: "A", expr: `{service_name=~"$service"} | json | rrn=~"$rrn.*" | trace_id=~"$trace_id.*"` }],
  options: { showTime: true, wrapLogMessage: true, sortOrder: "Descending", enableLogDetails: true, prettifyLogMessage: false, dedupStrategy: "none" },
});
next(12);

const dashboard = {
  title: "Mini Switch Transaccional",
  uid: "mini-switch-overview",
  description: "Autorizaciones ISO 8583 de punta a punta: negocio, seguridad, dependencias, JVM y logs correlacionados por traza",
  tags: ["mini-switch", "iso8583", "pagos"],
  timezone: "browser",
  schemaVersion: 39,
  version: 1,
  refresh: "10s",
  time: { from: "now-1h", to: "now" },
  graphTooltip: 1,
  editable: true,
  templating: { list: [
    { name: "environment", label: "Entorno", type: "query", datasource: PROM, query: { query: "label_values(jvm_info, environment)", refId: "env" }, includeAll: true, multi: true, current: { text: "All", value: "$__all" }, allValue: ".*", refresh: 2 },
    { name: "service", label: "Servicio", type: "query", datasource: PROM, query: { query: "label_values(jvm_info, application)", refId: "svc" }, includeAll: true, multi: true, current: { text: "All", value: "$__all" }, allValue: ".*", refresh: 2 },
    { name: "rrn", label: "RRN", type: "textbox", query: "", current: { text: "", value: "" } },
    { name: "trace_id", label: "trace.id", type: "textbox", query: "", current: { text: "", value: "" } },
  ] },
  annotations: { list: [] },
  links: [],
  panels,
};

writeFileSync(process.argv[2], JSON.stringify(dashboard, null, 2) + "\n");
console.log(`panels=${panels.length}`);

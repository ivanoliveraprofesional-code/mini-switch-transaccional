-- Spec preparacion-m4: contexto W3C de la traza en curso al encolar (traceparent, tracestate, baggage rrn). El relay
-- publica el evento dentro de esa traza. Vacio si no habia traza (p. ej. una carga de fondos administrativa).
-- Nunca PAN ni token: la lista de campos la cierra TraceContextCapture.
ALTER TABLE outbox_event ADD COLUMN trace_context jsonb NOT NULL DEFAULT '{}'::jsonb;

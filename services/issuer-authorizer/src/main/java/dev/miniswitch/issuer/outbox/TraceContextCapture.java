package dev.miniswitch.issuer.outbox;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Contexto de propagacion de la traza en curso para guardarlo con un evento del outbox (spec preparacion-m4): el relay
 * lo publica despues, en otra transaccion, y con esto el evento sigue en la misma traza que la autorizacion.
 *
 * <p>Solo se guardan los campos W3C ({@code traceparent}, {@code tracestate}) y, del baggage, el {@code rrn}: nada
 * que pueda llevar un PAN o un token (lista cerrada, no "todo lo que el propagador ponga").
 */
public final class TraceContextCapture {

    static final Set<String> CAMPOS = Set.of("traceparent", "tracestate");

    private TraceContextCapture() {
    }

    /** Sin tracing (tests, herramientas): siempre vacio. */
    public static Supplier<Map<String, String>> none() {
        return Map::of;
    }

    public static Supplier<Map<String, String>> of(Tracer tracer, Propagator propagator) {
        if (tracer == null || propagator == null) {
            return none();
        }
        return () -> {
            Span span = tracer.currentSpan();
            if (span == null) {
                return Map.of();
            }
            Map<String, String> all = new HashMap<>();
            propagator.inject(span.context(), all, Map::put);
            return filter(all);
        };
    }

    /** Lista cerrada: traceparent, tracestate y el rrn del baggage. */
    static Map<String, String> filter(Map<String, String> fields) {
        Map<String, String> out = new HashMap<>();
        for (String k : CAMPOS) {
            String v = fields.get(k);
            if (v != null && !v.isBlank()) {
                out.put(k, v);
            }
        }
        String baggage = fields.get("baggage");
        if (baggage != null) {
            for (String entry : baggage.split(",")) {
                String e = entry.trim();
                if (e.startsWith("rrn=")) {
                    out.put("baggage", e);
                }
            }
        }
        return Map.copyOf(out);
    }
}

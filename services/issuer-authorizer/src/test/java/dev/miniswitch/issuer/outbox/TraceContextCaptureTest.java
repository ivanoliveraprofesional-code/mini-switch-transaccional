package dev.miniswitch.issuer.outbox;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TraceContextCaptureTest {

    /** P3 (spec preparacion-m4): lista cerrada; nada que el propagador agregue (p. ej. un token) llega al outbox. */
    @Test
    void soloQuedanLosCamposW3cYElRrnDelBaggage() {
        Map<String, String> todo = Map.of(
                "traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "tracestate", "vendor=1",
                "baggage", "pan_token=4111110000001112, rrn=533010000123,otro=x",
                "x-pan", "4111111111111111");
        assertThat(TraceContextCapture.filter(todo)).containsOnly(
                Map.entry("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"),
                Map.entry("tracestate", "vendor=1"),
                Map.entry("baggage", "rrn=533010000123"));
    }

    @Test
    void sinTracingOSinTrazaEnCursoQuedaVacio() {
        assertThat(TraceContextCapture.of(null, null).get()).isEmpty();
        assertThat(TraceContextCapture.of(io.micrometer.tracing.Tracer.NOOP,
                io.micrometer.tracing.propagation.Propagator.NOOP).get()).isEmpty();
        assertThat(TraceContextCapture.filter(Map.of("baggage", "otro=1"))).isEmpty();
    }
}

package dev.miniswitch.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SwitchTelemetryTest {

    MeterRegistry meters = new SimpleMeterRegistry();
    ObservationRegistry registry = ObservationRegistry.create();

    SwitchTelemetry telemetry() {
        registry.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
        return new SwitchTelemetry(registry, null);
    }

    @Test
    void cadaUnidadGeneraUnTimerConTagsDeResultado() {
        SwitchTelemetry t = telemetry();
        try (var u = t.start("gateway.message", "RRN1")) {
            u.low("mti", "0200").high("terminal_id", "ATM1").high("nulo", null).outcome("00");
        }
        try (var u = t.start("gateway.message", null)) {
            u.low("mti", "0200").low("issuer", null).outcome("51");
        }
        Timer ok = meters.find("switch.gateway.message").tags("outcome", "approved", "response_code", "00").timer();
        Timer ko = meters.find("switch.gateway.message").tags("outcome", "declined", "response_code", "51",
                "issuer", "none").timer();
        assertThat(ok).isNotNull();
        assertThat(ok.count()).isEqualTo(1);
        assertThat(ko).isNotNull();
        assertThat(meters.find("switch.gateway.message").tag("terminal_id", "ATM1").timer())
                .as("alta cardinalidad nunca va a las metricas").isNull();
    }

    @Test
    void sinResultadoQuedaComoError() {
        SwitchTelemetry t = telemetry();
        try (var u = t.start("issuer.authorization", "R")) {
            u.error(new IllegalStateException("x"));
        }
        assertThat(meters.find("switch.issuer.authorization").tags("outcome", "error").timer()).isNotNull();
    }

    @Test
    void observeDevuelveElValorYRegistraErrores() {
        SwitchTelemetry t = telemetry();
        assertThat(t.observe("router.route", () -> 42)).isEqualTo(42);
        assertThatThrownBy(() -> t.observe("router.route", () -> {
            throw new IllegalStateException("falla");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(meters.find("switch.router.route").timers()).isNotEmpty();
    }

    @Test
    void noopNoFalla() {
        try (var u = SwitchTelemetry.noop().start("x", "rrn")) {
            u.outcome("00");
        }
        assertThat(new SwitchObservabilityAutoConfiguration()).isNotNull();
    }
}

package dev.miniswitch.observability;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityDefaultsTest {

    @Test
    void agregaDefaultsConLaMenorPrecedencia() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("app",
                Map.of("management.server.port", "9999", "spring.application.name", "gw")));
        new ObservabilityDefaults().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getPropertySources().stream().reduce((a, b) -> b).orElseThrow().getName())
                .isEqualTo(ObservabilityDefaults.SOURCE_NAME);
        assertThat(env.getProperty("management.server.port")).isEqualTo("9999");
        assertThat(env.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,info,prometheus,openapi");
        assertThat(env.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
        assertThat(env.getProperty("management.tracing.baggage.remote-fields")).isEqualTo("rrn");
        assertThat(env.getProperty("management.metrics.tags.application")).isEqualTo("gw");
        assertThat(env.getProperty("spring.kafka.listener.observation-enabled")).isEqualTo("true");
        assertThat(env.getProperty("server.shutdown")).isEqualTo("graceful");
    }

    @Test
    void elExportOtlpSoloSeHabilitaSiHayColector() {
        StandardEnvironment sin = new StandardEnvironment();
        sin.getPropertySources().addFirst(new MapPropertySource("app", Map.of()));
        new ObservabilityDefaults().postProcessEnvironment(sin, new SpringApplication());
        assertThat(sin.getProperty("management.tracing.export.otlp.enabled")).isEqualTo("false");

        StandardEnvironment con = new StandardEnvironment();
        con.getPropertySources().addFirst(new MapPropertySource("app",
                Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "http://otel:4318")));
        new ObservabilityDefaults().postProcessEnvironment(con, new SpringApplication());
        assertThat(con.getProperty("management.tracing.export.otlp.enabled")).isEqualTo("true");
        assertThat(con.getProperty("management.opentelemetry.tracing.export.otlp.endpoint")).isEqualTo("http://otel:4318/v1/traces");
        assertThat(new ObservabilityDefaults().getOrder()).isEqualTo(Integer.MAX_VALUE);
    }
}

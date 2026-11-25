package dev.miniswitch.issuer.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxMetricsTest {

    @Test
    void sinBaseLosGaugesSonNaNYNoCero() {
        // Base inalcanzable: el gauge no debe mentir mostrando 0 pendientes.
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/nada", "x", "y");
        var registry = new SimpleMeterRegistry();
        new OutboxMetrics(JdbcClient.create(ds)).bindTo(registry);
        assertThat(registry.get("switch.outbox.pending").gauge().value()).isNaN();
        assertThat(registry.get("switch.outbox.oldest.age").gauge().value()).isNaN();
    }
}

package dev.miniswitch.issuer.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Gauges del outbox, evaluados en cada scrape (consulta sobre el indice parcial de pendientes):
 * <ul>
 *   <li>{@code switch.outbox.pending}: eventos sin publicar. Crece si Kafka esta caido.</li>
 *   <li>{@code switch.outbox.oldest.age}: segundos del evento pendiente mas viejo (alerta de relay trabado).</li>
 * </ul>
 * Si la base no responde, devuelven NaN (el dashboard lo muestra como sin datos, no como cero).
 */
@Component
public class OutboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final JdbcClient jdbc;

    public OutboxMetrics(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("switch.outbox.pending", this, OutboxMetrics::pending)
                .description("eventos del outbox sin publicar").baseUnit("events").register(registry);
        Gauge.builder("switch.outbox.oldest.age", this, OutboxMetrics::oldestAgeSeconds)
                .description("antiguedad del evento pendiente mas viejo").baseUnit("seconds").register(registry);
    }

    double pending() {
        try {
            return java.util.Objects.requireNonNull(jdbc.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL")
                    .query(Long.class).single(), "consulta escalar sin valor");
        } catch (RuntimeException e) {
            log.debug("no se pudo medir el outbox: {}", e.getClass().getSimpleName());
            return Double.NaN;
        }
    }

    double oldestAgeSeconds() {
        try {
            return java.util.Objects.requireNonNull(jdbc.sql("""
                            SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)::float8
                              FROM outbox_event WHERE published_at IS NULL""")
                    .query(Double.class).single(), "consulta escalar sin valor");
        } catch (RuntimeException e) {
            log.debug("no se pudo medir el outbox: {}", e.getClass().getSimpleName());
            return Double.NaN;
        }
    }
}

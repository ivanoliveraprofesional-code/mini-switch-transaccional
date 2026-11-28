package dev.miniswitch.issuer.outbox;

import dev.miniswitch.api.Topics;
import dev.miniswitch.issuer.config.IssuerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Relay del outbox (ADR 0005): publica en Kafka los eventos pendientes, en orden de creacion,
 * con el account id como clave (orden por cuenta). Semantica at-least-once: si se cae despues de
 * publicar y antes de marcar, el evento se re-publica; los consumidores deduplican por event_id.
 * {@code FOR UPDATE SKIP LOCKED} permite varias instancias sin publicar dos veces en paralelo.
 *
 * <p>Cada evento se publica dentro de un span {@code outbox.publish} hijo de la traza que estaba en curso al encolarlo
 * ({@code outbox_event.trace_context}, spec preparacion-m4): el registro de Kafka lleva el {@code traceparent} de la
 * autorizacion y los logs del relay su {@code traceId} y {@code rrn}.
 */
@Component
@ConditionalOnProperty(name = "issuer.outbox.relay-enabled", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final IssuerProperties props;
    private final io.micrometer.tracing.Tracer tracer;
    private final io.micrometer.tracing.propagation.Propagator propagator;
    private final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();

    public OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
                       IssuerProperties props,
                       org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer> tracer,
                       org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.propagation.Propagator> propagator) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.props = props;
        this.tracer = tracer.getIfAvailable(() -> io.micrometer.tracing.Tracer.NOOP);
        this.propagator = propagator.getIfAvailable(() -> io.micrometer.tracing.propagation.Propagator.NOOP);
    }

    record Pending(UUID id, String key, String type, String payload, java.util.Map<String, String> trace) {
    }

    @Scheduled(fixedDelayString = "${issuer.outbox.poll-millis:500}")
    public void drain() {
        Integer published;
        do {
            published = tx.execute(status -> publishBatch());
        } while (published != null && published == props.outbox().batchSize());
    }

    int publishBatch() {
        List<Pending> batch = jdbc.sql("""
                        SELECT event_id, aggregate_id, event_type, payload::text AS payload,
                               trace_context::text AS trace
                          FROM outbox_event WHERE published_at IS NULL
                         ORDER BY created_at, event_id
                         LIMIT :n FOR UPDATE SKIP LOCKED""")
                .param("n", props.outbox().batchSize())
                .query((rs, i) -> new Pending(rs.getObject("event_id", UUID.class), rs.getString("aggregate_id"),
                        rs.getString("event_type"), rs.getString("payload"), traceOf(rs.getString("trace"))))
                .list();
        for (Pending p : batch) {
            try {
                var record = new org.apache.kafka.clients.producer.ProducerRecord<>(Topics.LEDGER_EVENTS, p.key(),
                        p.payload());
                record.headers().add("event-id", p.id().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                record.headers().add("event-type", p.type().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                publishInTrace(p, record);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                markPublished(batch.subList(0, batch.indexOf(p)));
                return 0;
            } catch (Exception e) {
                // Kafka caido: se corta el lote; lo ya publicado se marca y el resto queda pendiente.
                log.warn("no se pudo publicar el evento {}: el outbox acumula hasta que vuelva Kafka", p.id());
                markPublished(batch.subList(0, batch.indexOf(p)));
                return 0;
            }
        }
        markPublished(batch);
        return batch.size();
    }

    /** Envia dentro de un span hijo de la traza guardada (o de una nueva si no habia). */
    private void publishInTrace(Pending p, org.apache.kafka.clients.producer.ProducerRecord<String, String> record)
            throws Exception {
        io.micrometer.tracing.Span span = p.trace().isEmpty()
                ? tracer.nextSpan().name("outbox.publish").start()
                : propagator.extract(p.trace(), java.util.Map::get).name("outbox.publish")
                        .kind(io.micrometer.tracing.Span.Kind.PRODUCER).start();
        span.tag("event_type", p.type());
        // El traceparent lo pone este span (productor, hijo de la traza guardada). Se envia con el Producer directo:
        // la observacion de KafkaTemplate no toma como padre un span que no sea una Observation y abria una traza
        // nueva (lo atrapo SwitchEndToEndIT P1).
        propagator.inject(span.context(), record.headers(), (h, k, v) -> {
            h.remove(k);
            h.add(k, v.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        });
        try (var ws = tracer.withSpan(span)) {
            java.util.concurrent.Future<org.apache.kafka.clients.producer.RecordMetadata> sent =
                    kafka.execute(producer -> producer.send(record));
            if (sent == null) {
                throw new IllegalStateException("el productor de Kafka no acepto el envio");
            }
            sent.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<String, String> traceOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return java.util.Map.of();
        }
        try {
            return json.readValue(raw, java.util.Map.class);
        } catch (tools.jackson.core.JacksonException e) {
            log.warn("contexto de traza ilegible en el outbox: el evento se publica en una traza nueva");
            return java.util.Map.of();
        }
    }

    private void markPublished(List<Pending> done) {
        for (Pending p : done) {
            jdbc.sql("UPDATE outbox_event SET published_at = now() WHERE event_id = :id").param("id", p.id()).update();
        }
    }
}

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
 */
@Component
@ConditionalOnProperty(name = "issuer.outbox.relay-enabled", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final IssuerProperties props;

    public OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
                       IssuerProperties props) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.tx = tx;
        this.props = props;
    }

    record Pending(UUID id, String key, String type, String payload) {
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
                        SELECT event_id, aggregate_id, event_type, payload::text AS payload
                          FROM outbox_event WHERE published_at IS NULL
                         ORDER BY created_at, event_id
                         LIMIT :n FOR UPDATE SKIP LOCKED""")
                .param("n", props.outbox().batchSize())
                .query((rs, i) -> new Pending(rs.getObject("event_id", UUID.class), rs.getString("aggregate_id"),
                        rs.getString("event_type"), rs.getString("payload")))
                .list();
        for (Pending p : batch) {
            try {
                var record = new org.apache.kafka.clients.producer.ProducerRecord<>(Topics.LEDGER_EVENTS, p.key(),
                        p.payload());
                record.headers().add("event-id", p.id().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                record.headers().add("event-type", p.type().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                kafka.send(record).get(5, TimeUnit.SECONDS);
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

    private void markPublished(List<Pending> done) {
        for (Pending p : done) {
            jdbc.sql("UPDATE outbox_event SET published_at = now() WHERE event_id = :id").param("id", p.id()).update();
        }
    }
}

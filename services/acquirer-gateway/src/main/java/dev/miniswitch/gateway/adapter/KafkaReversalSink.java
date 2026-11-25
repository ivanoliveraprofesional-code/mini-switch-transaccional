package dev.miniswitch.gateway.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.gateway.processing.ReversalSink;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * "Store" del store-and-forward de reversos: publica en {@code auth.reversals} (clave = token, {@code acks=all}).
 * Kafka es el almacenamiento durable; el router hace el "forward" hasta el acuse del emisor.
 *
 * <p>Si Kafka no acepta el mensaje, el reverso queda en un buffer FIFO (un solo publicador: se conserva el orden) y se
 * reintenta con backoff exponencial. Con {@link FileReversalJournal} configurado, el reverso se escribe a disco (fsync)
 * ANTES de acusarlo a la terminal y se recupera al reiniciar: sobrevive a un reinicio del gateway con Kafka caido.
 *
 * <p>Metricas: {@code switch.gateway.saf.pending} (en buffer), {@code switch.gateway.reversals} (origen, resultado).
 */
public class KafkaReversalSink implements ReversalSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KafkaReversalSink.class);

    record Pending(String id, AuthorizationRequest reversal, Origin origin) {
    }

    /** Lo que se guarda en el journal (sin PAN: el reverso ya esta tokenizado). */
    record Stored(AuthorizationRequest reversal, Origin origin) {
    }

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final BlockingDeque<Pending> buffer;
    private final Duration sendTimeout;
    private final Duration maxBackoff;
    private final Thread publisher;
    private volatile boolean running = true;
    private final FileReversalJournal journal;

    public KafkaReversalSink(KafkaTemplate<String, String> kafka, ObjectMapper json, MeterRegistry meters,
                             int capacity, Duration sendTimeout, Duration maxBackoff) {
        this(kafka, json, meters, capacity, sendTimeout, maxBackoff, null);
    }

    public KafkaReversalSink(KafkaTemplate<String, String> kafka, ObjectMapper json, MeterRegistry meters,
                             int capacity, Duration sendTimeout, Duration maxBackoff, FileReversalJournal journal) {
        this.journal = journal;
        this.kafka = kafka;
        this.json = json;
        this.meters = meters;
        this.buffer = new LinkedBlockingDeque<>(capacity);
        this.sendTimeout = sendTimeout;
        this.maxBackoff = maxBackoff;
        if (journal != null) {
            for (var e : journal.recovered()) {
                try {
                    Stored s = json.readValue(e.getValue(), Stored.class);
                    if (!buffer.offerLast(new Pending(e.getKey(), s.reversal(), s.origin()))) {
                        log.error("SAF: el buffer no alcanza para los pendientes recuperados");
                    }
                } catch (JsonProcessingException ex) {
                    log.error("SAF: entrada ilegible en el journal: se descarta {}", e.getKey());
                    journal.ack(e.getKey());
                }
            }
        }
        Gauge.builder("switch.gateway.saf.pending", buffer, BlockingDeque::size)
                .description("reversos esperando que Kafka los acepte").baseUnit("reversals").register(meters);
        this.publisher = Thread.ofVirtual().name("saf-reversals").start(this::publishLoop);
    }

    @Override
    public boolean submit(AuthorizationRequest reversal, Origin origin) {
        if (!reversal.isReversal()) {
            throw new IllegalArgumentException("no es un reverso: " + reversal.mti());
        }
        String id = java.util.UUID.randomUUID().toString();
        boolean accepted = buffer.remainingCapacity() > 0;
        if (accepted && journal != null) {
            try {
                journal.append(id, json.writeValueAsString(new Stored(reversal, origin)));
            } catch (JsonProcessingException | RuntimeException e) {
                log.error("SAF: no se pudo escribir el journal: se rechaza el reverso de rrn={}", reversal.rrn());
                accepted = false;
            }
        }
        accepted = accepted && buffer.offerLast(new Pending(id, reversal, origin));
        count(origin, accepted ? "queued" : "rejected_full");
        if (!accepted) {
            log.error("SAF de reversos lleno: se rechaza el reverso de rrn={}", reversal.rrn());
        }
        return accepted;
    }

    private void publishLoop() {
        long backoffMillis = 100;
        while (running) {
            Pending next;
            try {
                next = buffer.pollFirst(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (next == null) {
                continue;
            }
            if (publish(next)) {
                if (journal != null) {
                    journal.ack(next.id());
                }
                backoffMillis = 100;
                count(next.origin(), "stored");
                continue;
            }
            // Kafka no acepto: vuelve al frente (orden) y se espera antes de reintentar.
            buffer.offerFirst(next);
            try {
                Thread.sleep(backoffMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            backoffMillis = Math.min(backoffMillis * 2, maxBackoff.toMillis());
        }
    }

    boolean publish(Pending p) {
        try {
            var record = new ProducerRecord<>(Topics.AUTH_REVERSALS, p.reversal().panToken().value(),
                    json.writeValueAsString(p.reversal()));
            record.headers().add("reversal-origin", p.origin().name().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            kafka.send(record).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.info("reverso rrn={} ({}) almacenado en {}", p.reversal().rrn(), p.origin(), Topics.AUTH_REVERSALS);
            return true;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("reverso no serializable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Kafka no acepto el reverso rrn={}: se reintenta ({})", p.reversal().rrn(),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    private void count(Origin origin, String outcome) {
        Counter.builder("switch.gateway.reversals").description("reversos originados por el gateway")
                .tag("origin", origin.name().toLowerCase()).tag("outcome", outcome)
                .register(meters).increment();
    }

    int pending() {
        return buffer.size();
    }

    @Override
    public void close() {
        running = false;
        publisher.interrupt();
        if (journal != null) {
            if (journal.size() > 0) {
                log.warn("el gateway se detiene con {} reversos en el journal: se recuperan al arrancar", journal.size());
            }
            journal.close();
        } else if (!buffer.isEmpty()) {
            log.error("el gateway se detiene con {} reversos sin almacenar en Kafka (SAF sin journal)", buffer.size());
        }
    }
}

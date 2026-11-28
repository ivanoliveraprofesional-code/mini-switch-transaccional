package dev.miniswitch.terminal;

import dev.miniswitch.api.Topics;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Publica la foto de estado de una terminal en {@code terminal.status} (clave = id de terminal, ADR 0030). */
public interface TerminalStatusPublisher {

    /** Publica y espera el acuse del broker. {@code false} si no se pudo (el llamador decide: reintentar, alertar). */
    boolean publish(TerminalStatusEvent event);

    /** Sin Kafka (tests): no publica nada. */
    static TerminalStatusPublisher none() {
        return e -> true;
    }

    static TerminalStatusPublisher kafka(Producer<String, String> producer, ObjectMapper json, Duration timeout) {
        return e -> {
            try {
                producer.send(new ProducerRecord<>(Topics.TERMINAL_STATUS, e.terminalId(), json.writeValueAsString(e)))
                        .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException | RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(TerminalStatusPublisher.class)
                        .error("no se pudo publicar el estado de la terminal {}: {}", e.terminalId(),
                                ex.getClass().getSimpleName());
                return false;
            }
        };
    }
}

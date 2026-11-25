package dev.miniswitch.router.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.router.routing.AdviceSink;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Guarda el advice de STIP en {@code auth.advices} (acks=all) de forma SINCRONA: el router recien responde 00 cuando
 * Kafka confirmo. Si Kafka no acepta, el STIP se anula (91).
 */
public class KafkaAdviceSink implements AdviceSink {

    private static final Logger log = LoggerFactory.getLogger(KafkaAdviceSink.class);

    private final KafkaTemplate<Object, Object> kafka;
    private final ObjectMapper json;
    private final Duration timeout;

    public KafkaAdviceSink(KafkaTemplate<Object, Object> kafka, ObjectMapper json, Duration timeout) {
        this.kafka = kafka;
        this.json = json;
        this.timeout = timeout;
    }

    @Override
    public boolean store(Advice advice) {
        try {
            kafka.send(new ProducerRecord<>(Topics.AUTH_ADVICES, advice.original().panToken().value(),
                    json.writeValueAsString(advice))).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("advice no serializable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.error("no se pudo guardar el advice de rrn={}: {}", advice.original().rrn(), e.getClass().getSimpleName());
            return false;
        }
    }
}

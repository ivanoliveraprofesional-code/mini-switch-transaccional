package dev.miniswitch.gateway.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.gateway.processing.RouterClient;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.requestreply.ReplyingKafkaTemplate;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Request/reply sobre Kafka (ADR 0005): publica en auth.requests con el token como clave (orden por
 * tarjeta) y espera la respuesta correlacionada en auth.responses.
 */
public class KafkaRouterClient implements RouterClient {

    private final ReplyingKafkaTemplate<String, String, String> kafka;
    private final ObjectMapper json;

    public KafkaRouterClient(ReplyingKafkaTemplate<String, String, String> kafka, ObjectMapper json) {
        this.kafka = kafka;
        this.json = json;
    }

    @Override
    public AuthorizationResponse authorize(AuthorizationRequest request, Duration timeout) throws RouterTimeoutException {
        try {
            var record = new ProducerRecord<>(Topics.AUTH_REQUESTS, request.panToken().value(),
                    json.writeValueAsString(request));
            var reply = kafka.sendAndReceive(record, timeout).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return json.readValue(reply.value(), AuthorizationResponse.class);
        } catch (TimeoutException | ExecutionException e) {
            throw new RouterTimeoutException("sin respuesta del router en " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RouterTimeoutException("interrumpido");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("mensaje no serializable", e);
        }
    }
}

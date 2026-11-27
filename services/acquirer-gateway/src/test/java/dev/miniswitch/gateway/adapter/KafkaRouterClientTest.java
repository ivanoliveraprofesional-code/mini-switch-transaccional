package dev.miniswitch.gateway.adapter;

import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.gateway.processing.RouterClient;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.requestreply.ReplyingKafkaTemplate;
import org.springframework.kafka.requestreply.RequestReplyFuture;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KafkaRouterClientTest {

    final ObjectMapper json = tools.jackson.databind.json.JsonMapper.builder().build();
    @SuppressWarnings("unchecked")
    final ReplyingKafkaTemplate<String, String, String> kafka = mock(ReplyingKafkaTemplate.class);
    final KafkaRouterClient client = new KafkaRouterClient(kafka, json);

    static AuthorizationRequest request() {
        return new AuthorizationRequest("0200", "011000", new PanToken("4111110000001112"), Money.of(1_000, "032"),
                "1125134900", "000001", "104900", "1125", "533010000001", "ATM00001", null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publicaConElTokenComoClaveYDevuelveLaRespuesta() throws Exception {
        AuthorizationRequest req = request();
        RequestReplyFuture<String, String, String> future = new RequestReplyFuture<>();
        String reply = json.writeValueAsString(AuthorizationResponse.declined(ResponseCode.INSUFFICIENT_FUNDS, req));
        future.complete(new ConsumerRecord<>("auth.responses", 0, 0, "k", reply));
        when(kafka.sendAndReceive(any(ProducerRecord.class), any(Duration.class))).thenAnswer(inv -> {
            ProducerRecord<String, String> sent = inv.getArgument(0);
            assertThat(sent.key()).isEqualTo("4111110000001112");
            assertThat(sent.topic()).isEqualTo("auth.requests");
            return future;
        });
        assertThat(client.authorize(req, Duration.ofSeconds(1)).responseCode())
                .isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);
    }

    @Test
    @SuppressWarnings("unchecked")
    void sinRespuestaEnElPlazoEsTimeout() {
        when(kafka.sendAndReceive(any(ProducerRecord.class), any(Duration.class))).thenReturn(new RequestReplyFuture<>());
        assertThatThrownBy(() -> client.authorize(request(), Duration.ofMillis(50)))
                .isInstanceOf(RouterClient.RouterTimeoutException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void falloDeKafkaEsTimeout() {
        RequestReplyFuture<String, String, String> future = new RequestReplyFuture<>();
        future.completeExceptionally(new IllegalStateException("broker caido"));
        when(kafka.sendAndReceive(any(ProducerRecord.class), any(Duration.class))).thenReturn(future);
        assertThatThrownBy(() -> client.authorize(request(), Duration.ofSeconds(1)))
                .isInstanceOf(RouterClient.RouterTimeoutException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void interrupcionRestauraElFlagYEsTimeout() {
        when(kafka.sendAndReceive(any(ProducerRecord.class), any(Duration.class))).thenReturn(new RequestReplyFuture<>());
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> client.authorize(request(), Duration.ofSeconds(5)))
                    .isInstanceOf(RouterClient.RouterTimeoutException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}

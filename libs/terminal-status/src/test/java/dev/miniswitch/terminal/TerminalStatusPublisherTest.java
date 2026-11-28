package dev.miniswitch.terminal;

import dev.miniswitch.api.Topics;
import dev.miniswitch.common.terminal.TerminalStatus;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TerminalStatusPublisherTest {

    static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    static final TerminalStatusEvent EV = new TerminalStatusEvent("ATM00001", TerminalStatus.QUARANTINED,
            List.of("D2"), Instant.parse("2026-11-28T12:00:00Z"), "acquirer-gateway");

    @Test
    void publicaLaFotoConClaveIgualALaTerminal() {
        MockProducer<String, String> p = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        assertThat(TerminalStatusPublisher.kafka(p, JSON, Duration.ofSeconds(1)).publish(EV)).isTrue();
        assertThat(p.history()).singleElement().satisfies(r -> {
            assertThat(r.topic()).isEqualTo(Topics.TERMINAL_STATUS);
            assertThat(r.key()).isEqualTo("ATM00001");
            assertThat(JSON.readValue(r.value(), TerminalStatusEvent.class)).isEqualTo(EV);
        });
    }

    @Test
    void siElBrokerRechazaDevuelveFalse() {
        MockProducer<String, String> p = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        TerminalStatusPublisher pub = TerminalStatusPublisher.kafka(p, JSON, Duration.ofSeconds(5));
        Thread.ofVirtual().start(() -> {
            while (!p.errorNext(new TopicAuthorizationException("sin ACL"))) {
                Thread.onSpinWait();
            }
        });
        assertThat(pub.publish(EV)).isFalse();
    }

    @Test
    void sinAcuseATiempoDevuelveFalse() {
        MockProducer<String, String> p = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        assertThat(TerminalStatusPublisher.kafka(p, JSON, Duration.ofMillis(50)).publish(EV)).isFalse();
    }

    @Test
    void interrumpidoDevuelveFalseYConservaLaInterrupcion() {
        MockProducer<String, String> p = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        Thread.currentThread().interrupt();
        try {
            assertThat(TerminalStatusPublisher.kafka(p, JSON, Duration.ofSeconds(5)).publish(EV)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void sinKafkaNoPublicaNada() {
        assertThat(TerminalStatusPublisher.none().publish(EV)).isTrue();
    }
}

package dev.miniswitch.gateway.adapter;

import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.gateway.processing.ReversalSink;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** "Store" del SAF de reversos: orden, reintentos mientras Kafka no acepta, limite del buffer y metricas. */
class KafkaReversalSinkTest {

    final ObjectMapper json = tools.jackson.databind.json.JsonMapper.builder().build();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    @SuppressWarnings("unchecked")
    final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    final List<ProducerRecord<String, String>> sent = new CopyOnWriteArrayList<>();
    KafkaReversalSink sink;

    @AfterEach
    void close() {
        if (sink != null) {
            sink.close();
        }
    }

    static AuthorizationRequest reversal(String stan) {
        return new AuthorizationRequest("0420", "011000", new PanToken("4111110000001112"), Money.of(1_000, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, null);
    }

    double counter(String origin, String outcome) {
        var c = meters.find("switch.gateway.reversals").tags("origin", origin, "outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @SuppressWarnings("unchecked")
    void publicaEnOrdenConElTokenComoClave() {
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        sink = new KafkaReversalSink(kafka, json, meters, 100, Duration.ofSeconds(1), Duration.ofMillis(200));
        for (int i = 1; i <= 5; i++) {
            assertThat(sink.submit(reversal(String.format("%06d", i)), ReversalSink.Origin.TERMINAL)).isTrue();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 5);
        assertThat(sent).allSatisfy(r -> {
            assertThat(r.topic()).isEqualTo(Topics.AUTH_REVERSALS);
            assertThat(r.key()).isEqualTo("4111110000001112");
            assertThat(new String(r.headers().lastHeader("reversal-origin").value())).isEqualTo("TERMINAL");
        });
        assertThat(sent).extracting(r -> r.value().contains("\"stan\":\"00000")).containsOnly(true);
        assertThat(sent.get(0).value()).contains("000001");
        assertThat(sent.get(4).value()).contains("000005");
        await().until(() -> counter("terminal", "stored") == 5);
        assertThat(meters.get("switch.gateway.saf.pending").gauge().value()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void siKafkaNoAceptaElReversoQuedaEnElBufferYSeReintentaSinPerderElOrden() {
        AtomicInteger calls = new AtomicInteger();
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            if (calls.incrementAndGet() <= 3) {
                return CompletableFuture.failedFuture(new IllegalStateException("broker caido"));
            }
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        sink = new KafkaReversalSink(kafka, json, meters, 100, Duration.ofSeconds(1), Duration.ofMillis(50));
        sink.submit(reversal("000001"), ReversalSink.Origin.ROUTER_TIMEOUT);
        sink.submit(reversal("000002"), ReversalSink.Origin.ISSUER_UNAVAILABLE);
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 2);
        assertThat(sent.get(0).value()).contains("000001");
        assertThat(sent.get(1).value()).contains("000002");
        assertThat(calls.get()).isGreaterThan(3);
        assertThat(sink.pending()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void conElBufferLlenoRechazaYLoCuenta() {
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker caido")));
        sink = new KafkaReversalSink(kafka, json, meters, 1, Duration.ofMillis(100), Duration.ofSeconds(10));
        assertThat(sink.submit(reversal("000001"), ReversalSink.Origin.TERMINAL)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> sink.pending() == 1);
        assertThat(sink.submit(reversal("000002"), ReversalSink.Origin.TERMINAL)).isFalse();
        assertThat(counter("terminal", "rejected_full")).isEqualTo(1);
    }

    /**
     * Regresion: el reverso que el publicador saco del buffer para mandarlo a Kafka sigue ocupando lugar. Antes se
     * aceptaba otro en su hueco y, si Kafka rechazaba el envio en vuelo, no podia volver al buffer lleno y se perdia.
     */
    @Test
    @SuppressWarnings("unchecked")
    void elReversoEnVueloOcupaLugarYNoSePierdeSiKafkaLoRechaza() {
        CompletableFuture<SendResult<String, String>> enVuelo = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                return enVuelo;
            }
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        sink = new KafkaReversalSink(kafka, json, meters, 2, Duration.ofSeconds(10), Duration.ofMillis(50));

        assertThat(sink.submit(reversal("000001"), ReversalSink.Origin.TERMINAL)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> calls.get() == 1);
        assertThat(sink.pending()).isEqualTo(1);
        assertThat(sink.submit(reversal("000002"), ReversalSink.Origin.TERMINAL)).isTrue();
        assertThat(sink.submit(reversal("000003"), ReversalSink.Origin.TERMINAL)).isFalse();

        enVuelo.completeExceptionally(new IllegalStateException("broker caido"));
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 2);
        assertThat(sent.get(0).value()).contains("000001");
        assertThat(sent.get(1).value()).contains("000002");
        await().until(() -> sink.pending() == 0);
        assertThat(counter("terminal", "stored")).isEqualTo(2);
        assertThat(counter("terminal", "rejected_full")).isEqualTo(1);
        assertThat(meters.get("switch.gateway.saf.pending").gauge().value()).isZero();
    }

    /**
     * Regresion: si el acuse en el journal falla (disco) despues de que Kafka acepto, el publicador no puede morir:
     * antes la excepcion salia del loop, el hilo terminaba en silencio y ningun reverso mas llegaba a Kafka.
     */
    @Test
    @SuppressWarnings("unchecked")
    void unAcuseFallidoEnElJournalNoDetieneAlPublicador(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        when(kafka.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        FileReversalJournal journal = org.mockito.Mockito.spy(new FileReversalJournal(dir));
        org.mockito.Mockito.doThrow(new java.io.UncheckedIOException(new java.io.IOException("disco lleno")))
                .doCallRealMethod().when(journal).ack(any());
        sink = new KafkaReversalSink(kafka, json, meters, 10, Duration.ofSeconds(1), Duration.ofMillis(50), journal);

        assertThat(sink.submit(reversal("000001"), ReversalSink.Origin.TERMINAL)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 1);
        assertThat(sink.submit(reversal("000002"), ReversalSink.Origin.TERMINAL)).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 2);
        await().until(() -> sink.pending() == 0);
        // El primero quedo sin acuse en el journal: se reenvia al reiniciar (el emisor es idempotente).
        assertThat(journal.size()).isEqualTo(1);
    }

    @Test
    void soloAceptaReversos() {
        sink = new KafkaReversalSink(kafka, json, meters, 10, Duration.ofSeconds(1), Duration.ofSeconds(1));
        AuthorizationRequest original = reversal("000001").asOriginal();
        assertThatThrownBy(() -> sink.submit(original, ReversalSink.Origin.TERMINAL))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

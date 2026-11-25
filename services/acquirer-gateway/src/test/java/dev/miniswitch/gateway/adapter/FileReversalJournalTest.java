package dev.miniswitch.gateway.adapter;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.gateway.processing.ReversalSink;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SAF durable (spec M2): un reverso aceptado sobrevive a un reinicio del gateway con Kafka caido. */
class FileReversalJournalTest {

    final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static AuthorizationRequest reversal(String stan) {
        return new AuthorizationRequest("0420", "011000", new PanToken("4111110000001112"), Money.of(1_000, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, null, 400L);
    }

    @Test
    void appendAckYRecuperacionConLineaFinalCortada(@TempDir Path dir) throws Exception {
        FileReversalJournal j = new FileReversalJournal(dir);
        j.append("a", "{\"x\":1}");
        j.append("b", "{\"x\":2}");
        j.ack("a");
        j.ack("zz"); // ack de algo desconocido: ignorado
        j.close();
        // simulamos un corte de energia a mitad de una escritura
        Files.writeString(dir.resolve("reversals.saf"), "P c {\"x\"", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);
        FileReversalJournal reabierto = new FileReversalJournal(dir);
        assertThat(reabierto.recovered()).extracting(e -> e.getKey()).containsExactly("b");
        reabierto.ack("b");
        assertThat(reabierto.size()).isZero();
        assertThat(Files.size(dir.resolve("reversals.saf"))).as("compactado").isZero();
        assertThatThrownBy(() -> reabierto.append("d", "{\n}")).isInstanceOf(IllegalArgumentException.class);
        reabierto.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void unReversoAceptadoConKafkaCaidoSobreviveAlReinicioYSePublicaAlVolver(@TempDir Path dir) {
        KafkaTemplate<String, String> caido = mock(KafkaTemplate.class);
        when(caido.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker caido")));
        KafkaReversalSink antes = new KafkaReversalSink(caido, json, new SimpleMeterRegistry(), 100,
                Duration.ofMillis(100), Duration.ofSeconds(10), new FileReversalJournal(dir));
        assertThat(antes.submit(reversal("000001"), ReversalSink.Origin.TERMINAL)).isTrue();
        assertThat(antes.submit(reversal("000002"), ReversalSink.Origin.ROUTER_TIMEOUT)).isTrue();
        antes.close(); // "reinicio" del gateway

        List<ProducerRecord<String, String>> sent = new CopyOnWriteArrayList<>();
        KafkaTemplate<String, String> vuelve = mock(KafkaTemplate.class);
        when(vuelve.send(any(ProducerRecord.class))).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(mock(SendResult.class));
        });
        FileReversalJournal journal = new FileReversalJournal(dir);
        assertThat(journal.recovered()).hasSize(2);
        KafkaReversalSink despues = new KafkaReversalSink(vuelve, json, new SimpleMeterRegistry(), 100,
                Duration.ofSeconds(1), Duration.ofSeconds(1), journal);
        await().atMost(Duration.ofSeconds(5)).until(() -> sent.size() == 2);
        assertThat(sent.get(0).value()).contains("000001").doesNotContain("4111111111111111");
        assertThat(sent.get(0).value()).contains("\"replacementAmountMinor\":400");
        assertThat(new String(sent.get(1).headers().lastHeader("reversal-origin").value())).isEqualTo("ROUTER_TIMEOUT");
        await().atMost(Duration.ofSeconds(5)).until(() -> journal.size() == 0);
        despues.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void siNoSePuedeEscribirElJournalElReversoNoSeAcepta(@TempDir Path dir) {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        FileReversalJournal journal = new FileReversalJournal(dir);
        journal.close(); // canal cerrado: toda escritura falla (equivale a disco lleno / volumen caido)
        KafkaReversalSink sink = new KafkaReversalSink(kafka, json, new SimpleMeterRegistry(), 100,
                Duration.ofMillis(100), Duration.ofSeconds(1), journal);
        assertThat(sink.submit(reversal("000003"), ReversalSink.Origin.TERMINAL))
                .as("sin persistencia no se acusa: la terminal reintenta con su propio SAF").isFalse();
        sink.close();
    }
}

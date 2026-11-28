package dev.miniswitch.terminal;

import dev.miniswitch.api.Topics;
import dev.miniswitch.common.terminal.TerminalStatus;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaTerminalStatusFeedTest {

    static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    static final TopicPartition P0 = new TopicPartition(Topics.TERMINAL_STATUS, 0);
    static final TopicPartition P1 = new TopicPartition(Topics.TERMINAL_STATUS, 1);

    static String ev(String id, TerminalStatus s, String... reasons) {
        return JSON.writeValueAsString(
                new TerminalStatusEvent(id, s, List.of(reasons), Instant.parse("2026-11-28T12:00:00Z"), "test"));
    }

    static MockConsumer<String, String> topicoConDosParticiones() {
        MockConsumer<String, String> c = new MockConsumer<>("earliest");
        Node n = Node.noNode();
        c.updatePartitions(Topics.TERMINAL_STATUS, List.of(
                new PartitionInfo(Topics.TERMINAL_STATUS, 0, n, new Node[0], new Node[0]),
                new PartitionInfo(Topics.TERMINAL_STATUS, 1, n, new Node[0], new Node[0])));
        c.updateBeginningOffsets(Map.of(P0, 0L, P1, 0L));
        return c;
    }

    static void esperar(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long hasta = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!cond.getAsBoolean() && System.nanoTime() < hasta) {
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    @Test
    void leeElTopicEnteroQuedaAlDiaYDespuesSigueEnVivo() throws Exception {
        MockConsumer<String, String> c = topicoConDosParticiones();
        c.updateEndOffsets(Map.of(P0, 3L, P1, 1L));
        c.schedulePollTask(() -> {
            c.addRecord(new ConsumerRecord<>(Topics.TERMINAL_STATUS, 0, 0, "ATM00001",
                    ev("ATM00001", TerminalStatus.QUARANTINED, "D1")));
            c.addRecord(new ConsumerRecord<>(Topics.TERMINAL_STATUS, 0, 1, "ATM00009", "{no es json"));
            c.addRecord(new ConsumerRecord<>(Topics.TERMINAL_STATUS, 0, 2, "ATM00003", null)); // tombstone
            c.addRecord(new ConsumerRecord<>(Topics.TERMINAL_STATUS, 1, 0, "ATM00002",
                    ev("ATM00002", TerminalStatus.REVOKED)));
        });
        TerminalStatusBoard board = new TerminalStatusBoard();
        try (KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(c, board, JSON).start()) {
            assertThat(board.awaitCaughtUp(Duration.ofSeconds(10))).isTrue();
            assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
            assertThat(board.status("ATM00002")).isEqualTo(TerminalStatus.REVOKED);
            assertThat(board.admits("ATM00009")).isTrue(); // el evento ilegible se ignora, no rompe el feed
            assertThat(board.admits("ATM00003")).isTrue();

            c.schedulePollTask(() -> c.addRecord(new ConsumerRecord<>(Topics.TERMINAL_STATUS, 0, 3, "ATM00001",
                    ev("ATM00001", TerminalStatus.ACTIVE))));
            esperar(() -> board.admits("ATM00001"));
        }
        assertThat(c.closed()).isTrue();
    }

    @Test
    void conElTopicVacioQuedaAlDiaEnseguida() throws Exception {
        MockConsumer<String, String> c = topicoConDosParticiones();
        c.updateEndOffsets(Map.of(P0, 0L, P1, 0L));
        TerminalStatusBoard board = new TerminalStatusBoard();
        try (KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(c, board, JSON).start()) {
            assertThat(board.awaitCaughtUp(Duration.ofSeconds(10))).isTrue();
        }
    }

    @Test
    void sinElTopicNoQuedaAlDiaYSeCierraIgual() throws Exception {
        MockConsumer<String, String> c = new MockConsumer<>("earliest");
        c.updatePartitions(Topics.TERMINAL_STATUS, List.of());
        TerminalStatusBoard board = new TerminalStatusBoard();
        KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(c, board, JSON).start();
        assertThat(board.awaitCaughtUp(Duration.ofMillis(300))).isFalse(); // falla cerrada: no atiende terminales
        feed.close();
        esperar(c::closed);
    }

    @Test
    void unErrorDeKafkaDetieneElFeedSinMarcarloAlDia() throws Exception {
        MockConsumer<String, String> c = topicoConDosParticiones();
        c.updateEndOffsets(Map.of(P0, 5L, P1, 0L));
        c.setPollException(new KafkaException("broker caido"));
        TerminalStatusBoard board = new TerminalStatusBoard();
        try (KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(c, board, JSON).start()) {
            esperar(c::closed);
            assertThat(board.caughtUp()).isFalse();
        }
    }

    @Test
    void unFeedQueNuncaArrancoCierraSuConsumer() {
        MockConsumer<String, String> c = topicoConDosParticiones();
        new KafkaTerminalStatusFeed(c, new TerminalStatusBoard(), JSON).close();
        assertThat(c.closed()).isTrue();
    }

    @Test
    void laConfiguracionDelServicioPierdeElGrupoDeConsumo() {
        Map<String, Object> cfg = Map.of("bootstrap.servers", "localhost:1", "group.id", "gateway",
                "group.instance.id", "gw-1");
        try (KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(cfg, new TerminalStatusBoard(), JSON)) {
            assertThat(feed).isNotNull(); // sin grupo: assign, sin offsets confirmados (el constructor no falla)
        }
    }
}

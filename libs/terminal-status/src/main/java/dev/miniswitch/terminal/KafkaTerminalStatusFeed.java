package dev.miniswitch.terminal;

import dev.miniswitch.api.Topics;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lee {@code terminal.status} entero desde el principio y despues en vivo, y lo vuelca en el {@link TerminalStatusBoard}.
 * Sin grupo de consumo: cada instancia necesita todas las particiones (por eso {@code assign}, no {@code subscribe}), y
 * no confirma offsets. El tablero queda al dia cuando la posicion alcanza el fin que tenia cada particion al empezar.
 */
public final class KafkaTerminalStatusFeed implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KafkaTerminalStatusFeed.class);

    private final Consumer<String, String> consumer;
    private final TerminalStatusBoard board;
    private final ObjectMapper json;
    private final Thread thread;
    private volatile boolean running = true;
    private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();

    /** {@code consumerConfig}: la configuracion de Kafka del servicio (bootstrap, TLS, SCRAM); se le quita el grupo. */
    public KafkaTerminalStatusFeed(Map<String, Object> consumerConfig, TerminalStatusBoard board, ObjectMapper json) {
        this(new KafkaConsumer<>(feedConfig(consumerConfig)), board, json);
    }

    private static Map<String, Object> feedConfig(Map<String, Object> consumerConfig) {
        Map<String, Object> cfg = new HashMap<>(consumerConfig);
        cfg.remove(ConsumerConfig.GROUP_ID_CONFIG);
        cfg.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
        cfg.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        cfg.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        cfg.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cfg.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cfg.putIfAbsent(ConsumerConfig.CLIENT_ID_CONFIG, "terminal-status-feed");
        return cfg;
    }

    /** Con un consumer ya armado (tests: {@code MockConsumer}). El feed lo cierra. */
    KafkaTerminalStatusFeed(Consumer<String, String> consumer, TerminalStatusBoard board, ObjectMapper json) {
        this.consumer = consumer;
        this.board = board;
        this.json = json;
        this.thread = Thread.ofPlatform().daemon().name("terminal-status-feed").unstarted(this::run);
    }

    /** Crea el feed y lo arranca; se cierra con {@link #close()} (en Spring: {@code destroyMethod}). */
    public static KafkaTerminalStatusFeed started(Map<String, Object> consumerConfig, TerminalStatusBoard board,
                                                  ObjectMapper json) {
        KafkaTerminalStatusFeed feed = new KafkaTerminalStatusFeed(consumerConfig, board, json);
        feed.start();
        return feed;
    }

    public KafkaTerminalStatusFeed start() {
        started.set(true);
        thread.start();
        return this;
    }

    private void run() {
        try {
            List<TopicPartition> partitions = waitForPartitions();
            if (partitions.isEmpty()) {
                return;
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            while (running) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    apply(r);
                }
                if (!board.caughtUp() && reached(end)) {
                    board.markCaughtUp();
                }
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } catch (RuntimeException e) {
            // Sin feed el tablero deja de actualizarse: quien atiende terminales no queda listo (falla cerrada).
            log.error("el feed de estado de terminales se detuvo: {}", e.getClass().getSimpleName(), e);
        } finally {
            consumer.close();
        }
    }

    private List<TopicPartition> waitForPartitions() {
        while (running) {
            List<PartitionInfo> info = consumer.partitionsFor(Topics.TERMINAL_STATUS, Duration.ofSeconds(10));
            if (info != null && !info.isEmpty()) {
                return info.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            }
            log.warn("el topic {} todavia no existe: se reintenta", Topics.TERMINAL_STATUS);
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return List.of();
            }
        }
        return List.of();
    }

    private boolean reached(Map<TopicPartition, Long> end) {
        for (var e : end.entrySet()) {
            if (consumer.position(e.getKey()) < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    private void apply(ConsumerRecord<String, String> r) {
        if (r.value() == null) {
            return; // tombstone: no se usan (una terminal no vuelve a "sin estado")
        }
        try {
            board.apply(json.readValue(r.value(), TerminalStatusEvent.class));
        } catch (JacksonException | IllegalArgumentException e) {
            log.error("evento ilegible en {} (clave {}): se ignora", Topics.TERMINAL_STATUS, r.key());
        }
    }

    @Override
    public void close() {
        running = false;
        if (!started.get()) {
            consumer.close(); // nunca arranco: el hilo no lo va a cerrar
            return;
        }
        consumer.wakeup();
        try {
            thread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

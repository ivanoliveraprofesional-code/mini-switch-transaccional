package dev.miniswitch.e2e;

import dev.miniswitch.tls.testing.TestPki;
import dev.miniswitch.tls.testing.TlsContainers;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;

import java.nio.file.Files;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TLS de datos (ADR 0018, segunda etapa): Kafka con certificado de cliente obligatorio y ACL por topic, y Postgres que
 * solo acepta TLS 1.3 con verificacion completa del servidor. Con los mismos archivos que el Compose.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TlsDatosIT {

    TestPki pki;
    TlsContainers.Kafka kafka;
    PostgreSQLContainer<?> pg;

    @BeforeAll
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pki = TestPki.create(Files.createTempDirectory("tls-datos-pki"));
        pg = TlsContainers.postgres(pki, "datos");
        Startables.deepStart(pg).join();
        kafka = TlsContainers.Kafka.start(pki);
    }

    @AfterAll
    void stop() {
        if (kafka != null) {
            kafka.close();
        }
        if (pg != null) {
            pg.stop();
        }
    }

    KafkaProducer<String, String> producer(TestPki.Material who) {
        Map<String, Object> p = new HashMap<>(kafka.clientProperties(who));
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("max.block.ms", "20000");
        p.put("delivery.timeout.ms", "20000");
        p.put("request.timeout.ms", "10000");
        return new KafkaProducer<>(p);
    }

    KafkaConsumer<String, String> consumer(TestPki.Material who, String group) {
        Map<String, Object> p = new HashMap<>(kafka.clientProperties(who));
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("group.id", group);
        p.put("auto.offset.reset", "earliest");
        return new KafkaConsumer<>(p);
    }

    @Test
    void cadaServicioPuedeExactamenteLoQueLeCorrespondeEnKafka() throws Exception {
        try (var gateway = producer(pki.service("acquirer-gateway"))) {
            gateway.send(new ProducerRecord<>("auth.requests", "4111110000001112", "0200")).get(30, TimeUnit.SECONDS);
        }
        try (var router = consumer(pki.service("switch-router"), "switch-router")) {
            router.subscribe(List.of("auth.requests"));
            ConsumerRecords<String, String> got = ConsumerRecords.empty();
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (got.isEmpty() && System.nanoTime() < deadline) {
                got = router.poll(Duration.ofSeconds(2));
            }
            assertThat(got.count()).isEqualTo(1);
        }
        // El emisor no puede inyectar autorizaciones: solo escribe ledger.events.
        try (var issuer = producer(pki.service("issuer-authorizer"))) {
            assertThatThrownBy(() -> issuer.send(new ProducerRecord<>("auth.requests", "x", "0200"))
                    .get(30, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(TopicAuthorizationException.class);
        }
        // El gateway no lee el ledger.
        try (var gateway = consumer(pki.service("acquirer-gateway"), "gateway-replies-espia")) {
            gateway.subscribe(List.of("ledger.events"));
            assertThatThrownBy(() -> gateway.poll(Duration.ofSeconds(15)))
                    .isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void kafkaRechazaSinTlsSinCertificadoYConUnCertificadoDeTerminal() {
        // Una terminal (otra CA) no pasa el handshake: el broker solo confia en la CA de servicios.
        try (var terminal = producer(pki.terminal("ATM00001"))) {
            assertThatThrownBy(() -> terminal.send(new ProducerRecord<>("auth.requests", "x", "0200"))
                    .get(30, TimeUnit.SECONDS)).isInstanceOf(Exception.class);
        }
        Map<String, Object> plain = new HashMap<>();
        plain.put("bootstrap.servers", kafka.bootstrapServers());
        plain.put("key.serializer", StringSerializer.class.getName());
        plain.put("value.serializer", StringSerializer.class.getName());
        plain.put("max.block.ms", "8000");
        try (var p = new KafkaProducer<String, String>(plain)) {
            assertThatThrownBy(() -> p.send(new ProducerRecord<>("auth.requests", "x", "0200")).get(15, TimeUnit.SECONDS))
                    .isInstanceOf(Exception.class);
        }
    }

    @Test
    void postgresSoloAceptaTls13YVerificaElNombreDelServidor() throws Exception {
        try (var c = DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki), pg.getUsername(), pg.getPassword());
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT ssl, version FROM pg_stat_ssl WHERE pid = pg_backend_pid()")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean(1)).isTrue();
            assertThat(rs.getString(2)).isEqualTo("TLSv1.3");
        }
        // Sin TLS: pg_hba lo rechaza (hostnossl reject).
        assertThatThrownBy(() -> DriverManager.getConnection(pg.getJdbcUrl() + "&sslmode=disable",
                pg.getUsername(), pg.getPassword()).close())
                .hasMessageContaining("no encryption");
        // Con otra CA: verify-full no confia en el servidor.
        String otraCa = TestPki.create(Files.createTempDirectory("otra-pki")).servicesCa().toString().replace('\\', '/');
        assertThatThrownBy(() -> DriverManager.getConnection(pg.getJdbcUrl() + "&sslmode=verify-full&sslrootcert="
                + otraCa, pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
        // Con un nombre que no esta en el certificado: verify-full lo rechaza.
        String porIp = TlsContainers.jdbcUrl(pg, pki).replace("localhost", "127.0.0.2");
        assertThatThrownBy(() -> DriverManager.getConnection(porIp, pg.getUsername(), pg.getPassword()).close())
                .isInstanceOf(java.sql.SQLException.class);
    }
}

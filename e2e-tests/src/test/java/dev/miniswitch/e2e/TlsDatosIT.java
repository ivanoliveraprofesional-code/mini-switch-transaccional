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
import org.testcontainers.postgresql.PostgreSQLContainer;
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
    PostgreSQLContainer pg;
    /** Certificado del emisor revocado ANTES de arrancar Postgres (que lee el CRL al iniciar o con un reload). */
    TestPki.Material revocado;

    @BeforeAll
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pki = TestPki.create(Files.createTempDirectory("tls-datos-pki"));
        revocado = pki.database("issuer-authorizer", "issuer_owner");
        pki.revoke(revocado);
        pg = TlsContainers.postgres(pki, "issuer");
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

    KafkaProducer<String, String> producer(String service) {
        return producer(pki.service(service), service);
    }

    /** Certificado de {@code who} y usuario SCRAM {@code user} (pueden no coincidir: negativos). */
    KafkaProducer<String, String> producer(TestPki.Material who, String user) {
        Map<String, Object> p = new HashMap<>(kafka.clientProperties(who, user));
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("max.block.ms", "20000");
        p.put("delivery.timeout.ms", "20000");
        p.put("request.timeout.ms", "10000");
        return new KafkaProducer<>(p);
    }

    KafkaConsumer<String, String> consumer(String service, String group) {
        Map<String, Object> p = new HashMap<>(kafka.clientProperties(pki.service(service), service));
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("group.id", group);
        p.put("auto.offset.reset", "earliest");
        return new KafkaConsumer<>(p);
    }

    @Test
    void cadaServicioPuedeExactamenteLoQueLeCorrespondeEnKafka() throws Exception {
        try (var gateway = producer("acquirer-gateway")) {
            gateway.send(new ProducerRecord<>("auth.requests", "4111110000001112", "0200")).get(30, TimeUnit.SECONDS);
        }
        try (var router = consumer("switch-router", "switch-router")) {
            router.subscribe(List.of("auth.requests"));
            ConsumerRecords<String, String> got = ConsumerRecords.empty();
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (got.isEmpty() && System.nanoTime() < deadline) {
                got = router.poll(Duration.ofSeconds(2));
            }
            assertThat(got.count()).isEqualTo(1);
        }
        // El emisor no puede inyectar autorizaciones: solo escribe ledger.events.
        try (var issuer = producer("issuer-authorizer")) {
            assertThatThrownBy(() -> issuer.send(new ProducerRecord<>("auth.requests", "x", "0200"))
                    .get(30, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(TopicAuthorizationException.class);
        }
        // El gateway no lee el ledger.
        try (var gateway = consumer("acquirer-gateway", "gateway-replies-espia")) {
            gateway.subscribe(List.of("ledger.events"));
            assertThatThrownBy(() -> gateway.poll(Duration.ofSeconds(15)))
                    .isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void kafkaRechazaSinTlsSinCertificadoYConUnCertificadoDeTerminal() {
        // Una terminal (otra CA) no pasa el handshake: el broker solo confia en la CA de servicios.
        try (var terminal = producer(pki.terminal("ATM00001"), "acquirer-gateway")) {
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

    /** ADR 0018 etapa 3: hacen falta el certificado Y la contrasena SCRAM, del mismo servicio. */
    @Test
    void kafkaExigeCertificadoYContrasenaDelMismoServicio() {
        // Certificado del router con la contrasena (robada) del gateway: sin permisos (ANONYMOUS).
        try (var robo = producer(pki.service("switch-router"), "acquirer-gateway")) {
            assertThatThrownBy(() -> robo.send(new ProducerRecord<>("auth.requests", "x", "0200"))
                    .get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(TopicAuthorizationException.class);
        }
        // Certificado del gateway con una contrasena equivocada: no autentica.
        Map<String, Object> p = new HashMap<>(kafka.clientProperties(pki.service("acquirer-gateway"), "acquirer-gateway"));
        p.put("sasl.jaas.config", "org.apache.kafka.common.security.scram.ScramLoginModule required "
                + "username=\"acquirer-gateway\" password=\"equivocada\";");
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("max.block.ms", "15000");
        try (var mal = new KafkaProducer<String, String>(p)) {
            assertThatThrownBy(() -> mal.send(new ProducerRecord<>("auth.requests", "x", "0200")).get(30, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(org.apache.kafka.common.errors.SaslAuthenticationException.class);
        }
        // Un certificado sin identidad SPIFFE, aunque sea de la CA de servicios y con la contrasena correcta: nada.
        try (var sinId = producer(pki.serviceWithoutIdentity("acquirer-gateway"), "acquirer-gateway")) {
            assertThatThrownBy(() -> sinId.send(new ProducerRecord<>("auth.requests", "x", "0200"))
                    .get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void elEstadoDeLasTerminalesSoloLoEscribenElGatewayYLaConciliacion() throws Exception {
        try (var gateway = producer("acquirer-gateway")) {
            gateway.send(new ProducerRecord<>("terminal.status", "ATM00001", "{}")).get(30, TimeUnit.SECONDS);
        }
        // qr-service no escribe en ningun topic: el broker lo corta ya a nivel de cluster (productor idempotente).
        try (var qr = producer("qr-service")) {
            // Segun el momento, la denegacion llega en el Future o ya en send() (productor en estado de error).
            assertThatThrownBy(() -> qr.send(new ProducerRecord<>("terminal.status", "ATM00001", "{}"))
                    .get(30, TimeUnit.SECONDS)).satisfies(e -> assertThat(causes(e))
                    .anyMatch(c -> c instanceof org.apache.kafka.common.errors.AuthorizationException));
        }
    }

    @Test
    void postgresSoloAceptaTls13YVerificaElNombreDelServidor() throws Exception {
        String url = TlsContainers.jdbcUrl(pg, pki, pki.database("issuer-authorizer", "issuer_owner"));
        try (var c = DriverManager.getConnection(url, pg.getUsername(), pg.getPassword());
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT ssl, version, client_dn FROM pg_stat_ssl WHERE pid = pg_backend_pid()")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean(1)).isTrue();
            assertThat(rs.getString(2)).isEqualTo("TLSv1.3");
            assertThat(rs.getString(3)).as("el servidor vio el certificado del cliente").contains("issuer_owner");
        }
        try (var c = DriverManager.getConnection(url, pg.getUsername(), pg.getPassword());
             ResultSet rs = c.createStatement().executeQuery("SHOW ssl_crl_file")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).as("Postgres aplica el CRL de las CA del switch").isEqualTo("/run/secrets/crl/crl.pem");
        }
        // Sin TLS: pg_hba lo rechaza (hostnossl reject).
        assertThatThrownBy(() -> DriverManager.getConnection(pg.getJdbcUrl() + "&sslmode=disable",
                pg.getUsername(), pg.getPassword()).close())
                .hasMessageContaining("no encryption");
        // Con otra CA: verify-full no confia en el servidor.
        String otraCa = TestPki.create(Files.createTempDirectory("otra-pki")).servicesCa().toString().replace(java.io.File.separatorChar, '/');
        assertThatThrownBy(() -> DriverManager.getConnection(pg.getJdbcUrl() + "&sslmode=verify-full&sslrootcert="
                + otraCa, pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
        // Con un nombre que no esta en el certificado: verify-full lo rechaza.
        String porIp = url.replace("localhost", "127.0.0.2");
        assertThatThrownBy(() -> DriverManager.getConnection(porIp, pg.getUsername(), pg.getPassword()).close())
                .isInstanceOf(java.sql.SQLException.class);
    }

    /** ADR 0018 etapa 3: Postgres exige certificado de cliente Y contrasena, y el certificado tiene que ser del rol. */
    @Test
    void postgresExigeElCertificadoDelServicioDuenoDelRolAdemasDeLaContrasena() {
        // TLS y contrasena correcta, pero sin certificado de cliente: rechazado.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrlWithoutClientCert(pg, pki),
                pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
        // Certificado valido de OTRO rol (el de la app no sirve para entrar como owner): rechazado.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki,
                pki.database("issuer-authorizer", "issuer_app")), pg.getUsername(), pg.getPassword()).close())
                .isInstanceOf(java.sql.SQLException.class);
        // Certificado de servicio comun (CN = nombre del servicio, no un rol): rechazado.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki, pki.service("issuer-authorizer")),
                pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
        // Certificado correcto con la contrasena equivocada: rechazado.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki,
                pki.database("issuer-authorizer", "issuer_owner")), pg.getUsername(), "equivocada").close())
                .isInstanceOf(java.sql.SQLException.class);
        // Un certificado de terminal (otra CA): rechazado.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki, pki.terminal("ATM00001")),
                pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
        // El certificado revocado del mismo servicio: el CRL lo rechaza.
        assertThatThrownBy(() -> DriverManager.getConnection(TlsContainers.jdbcUrl(pg, pki, revocado),
                pg.getUsername(), pg.getPassword()).close()).isInstanceOf(java.sql.SQLException.class);
    }

    static java.util.List<Throwable> causes(Throwable t) {
        java.util.List<Throwable> out = new java.util.ArrayList<>();
        for (Throwable c = t; c != null && !out.contains(c); c = c.getCause()) {
            out.add(c);
        }
        return out;
    }
}

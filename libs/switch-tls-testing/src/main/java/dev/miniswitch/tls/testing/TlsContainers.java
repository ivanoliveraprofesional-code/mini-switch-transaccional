package dev.miniswitch.tls.testing;

import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Kafka y Postgres con TLS para los tests (ADR 0018), montando <b>los mismos archivos</b> que el Compose
 * ({@code deploy/compose/kafka} y {@code deploy/compose/postgres}): lo que se prueba es lo que se despliega.
 * <b>Solo tests.</b>
 */
public final class TlsContainers {

    public static final String KAFKA_IMAGE = "apache/kafka:4.3.0";
    public static final String POSTGRES_IMAGE = "postgres:17-alpine";
    public static final String VALKEY_IMAGE = "valkey/valkey:9.2.1-alpine";

    private TlsContainers() {
    }

    // ------------------------------------------------------------------------------------------------- Postgres

    /**
     * Postgres que solo acepta TLS 1.3 con certificado de cliente + contrasena (ADR 0018 etapa 3), con el
     * {@code pg_hba.conf} del Compose (CN del certificado == rol). El owner es {@code <base>_owner}, como en el
     * Compose. Certificado del servidor: svc/postgres. Los clientes usan {@link TestPki#database}.
     */
    @SuppressWarnings("resource")
    public static PostgreSQLContainer postgres(TestPki pki, String database) {
        TestPki.Material m = pki.service("postgres");
        Path dir = repoFile("deploy/compose/postgres");
        return new PostgreSQLContainer(POSTGRES_IMAGE).withDatabaseName(database).withUsername(database + "_owner")
                .withCopyFileToContainer(MountableFile.forHostPath(m.cert()), "/run/secrets/tls/cert.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(m.key()), "/run/secrets/tls/key.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(m.ca()), "/run/secrets/tls/ca.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(pki.crl()), "/run/secrets/crl/crl.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("tls-entrypoint.sh"), 0755),
                        "/etc/mini-switch/postgres/tls-entrypoint.sh")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("pg_hba.conf")),
                        "/etc/mini-switch/postgres/pg_hba.conf")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/etc/mini-switch/postgres/tls-entrypoint.sh"))
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
    }

    /**
     * URL JDBC con {@code sslmode=verify-full} contra la CA de servicios y el certificado de cliente de {@code client}
     * ({@code PemSslSocketFactory}), como en el Compose.
     */
    public static String jdbcUrl(PostgreSQLContainer pg, TestPki pki, TestPki.Material client) {
        String url = pg.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "sslmode=verify-full"
                + "&sslfactory=dev.miniswitch.tls.jdbc.PemSslSocketFactory"
                + "&sslrootcert=" + slash(pki.servicesCa()) + "&sslcert=" + slash(client.cert())
                + "&sslkey=" + slash(client.key());
    }

    /** Solo TLS, sin certificado de cliente (negativos). */
    public static String jdbcUrlWithoutClientCert(PostgreSQLContainer pg, TestPki pki) {
        String url = pg.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "sslmode=verify-full&sslrootcert=" + slash(pki.servicesCa());
    }

    private static String slash(Path p) {
        return p.toAbsolutePath().toString().replace(java.io.File.separatorChar, '/');
    }

    // ------------------------------------------------------------------------------------------------- Valkey

    /**
     * Valkey de qr-service (ADR 0034) con el {@code valkey.conf} y el entrypoint del Compose: solo TLS 1.3 con
     * certificado de cliente de la CA de servicios y el usuario ACL {@code qr-service} con {@code password}.
     * Certificado del servidor: svc/valkey. Puerto TLS: 6379.
     */
    @SuppressWarnings("resource")
    public static GenericContainer<?> valkey(TestPki pki, String password) {
        TestPki.Material m = pki.service("valkey");
        Path dir = repoFile("deploy/compose/valkey");
        return new GenericContainer<>(VALKEY_IMAGE).withExposedPorts(6379)
                .withEnv("VALKEY_QR_PASSWORD", password)
                .withCopyFileToContainer(MountableFile.forHostPath(m.cert(), 0644), "/run/secrets/tls/cert.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(m.key(), 0644), "/run/secrets/tls/key.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(m.ca(), 0644), "/run/secrets/tls/ca.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("valkey.conf")),
                        "/etc/mini-switch/valkey/valkey.conf")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("entrypoint.sh"), 0755),
                        "/etc/mini-switch/valkey/entrypoint.sh")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/etc/mini-switch/valkey/entrypoint.sh"))
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))
                .withStartupTimeout(Duration.ofMinutes(1));
    }

    /** Propiedades de Spring Data Redis para hablar con {@link #valkey} como qr-service. */
    public static Map<String, String> valkeySpringProperties(GenericContainer<?> valkey, String password) {
        return Map.of("spring.data.redis.host", "localhost",
                "spring.data.redis.port", Integer.toString(valkey.getMappedPort(6379)),
                "spring.data.redis.ssl.enabled", "true",
                "spring.data.redis.username", "qr-service",
                "spring.data.redis.password", password);
    }

    // ------------------------------------------------------------------------------------------------- Kafka

    /**
     * Kafka con TLS, certificado de cliente obligatorio + SCRAM atados por el principal builder SPIFFE y las ACL del
     * switch ({@code kafka/init.sh}), con el mismo {@code server.properties} que el Compose.
     */
    public static final class Kafka implements AutoCloseable {

        /** Servicios con usuario SCRAM en el broker de prueba (los mismos que en el Compose). */
        public static final List<String> SCRAM_USERS = List.of("acquirer-gateway", "switch-router",
                "issuer-authorizer", "clearing-recon", "qr-service", "kafka-admin");

        /** Contrasena SCRAM de prueba de un servicio: derivada del nombre, <b>solo tests</b>. */
        public static String password(String service) {
            return "test-scram-" + service;
        }

        private final GenericContainer<?> container;
        private final TestPki pki;
        private final int port;

        @SuppressWarnings("resource")
        Kafka(TestPki pki) {
            this.pki = pki;
            this.port = freePort();
            TestPki.Material broker = pki.service("kafka");
            TestPki.Material admin = pki.service("kafka-admin");
            Path dir = repoFile("deploy/compose/kafka");
            // El principal builder va en el classpath del broker, como en la imagen del Compose (mvn package antes).
            Path principal = repoFile("libs/kafka-spiffe-principal/target/kafka-spiffe-principal.jar");
            String scram = String.join(" ", SCRAM_USERS.stream().map(u -> u + "=" + password(u)).toList());
            // Listeners de clientes (SASL_SSL): el de afuera (anunciado en el puerto fijo del host) y uno interno para
            // kafka-init, que corre dentro del contenedor. BROKER y CONTROLLER como en el Compose.
            container = new GenericContainer<>(KAFKA_IMAGE)
                    .withEnv("KAFKA_SCRAM_CREDENTIALS", scram)
                    .withCopyFileToContainer(MountableFile.forHostPath(principal),
                            "/opt/kafka/libs/kafka-spiffe-principal.jar")
                    .withCopyFileToContainer(MountableFile.forHostPath(broker.bundle()), "/run/secrets/tls/bundle.pem")
                    .withCopyFileToContainer(MountableFile.forHostPath(broker.ca()), "/run/secrets/tls/ca.pem")
                    .withCopyFileToContainer(MountableFile.forHostPath(admin.bundle()), "/run/secrets/admin/bundle.pem")
                    .withCopyFileToContainer(MountableFile.forHostPath(admin.ca()), "/run/secrets/admin/ca.pem")
                    .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("server.properties")),
                            "/etc/mini-switch/kafka/server.properties")
                    .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("tls-start.sh"), 0755),
                            "/etc/mini-switch/kafka/tls-start.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("init.sh"), 0755),
                            "/etc/mini-switch/kafka/init.sh")
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/bin/bash"))
                    .withCommand("/etc/mini-switch/kafka/tls-start.sh",
                            "--override", "listeners=CLIENTS://:9092,INTERNAL://:9095,BROKER://127.0.0.1:9094,"
                                    + "CONTROLLER://localhost:9093",
                            "--override", "advertised.listeners=CLIENTS://localhost:" + port
                                    + ",INTERNAL://localhost:9095,BROKER://127.0.0.1:9094",
                            "--override", "listener.security.protocol.map=CLIENTS:SASL_SSL,INTERNAL:SASL_SSL,"
                                    + "BROKER:SSL,CONTROLLER:SSL",
                            "--override", "listener.name.internal.scram-sha-512.sasl.jaas.config="
                                    + "org.apache.kafka.common.security.scram.ScramLoginModule required;",
                            "--override", "listener.name.internal.ssl.client.auth=required")
                    .withTmpFs(Map.of("/var/lib/kafka/data", "rw,mode=1777")) // Kafka corre como appuser, no root
                    .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));
            container.setPortBindings(List.of(port + ":9092"));
        }

        public static Kafka start(TestPki pki) {
            Kafka k = new Kafka(pki);
            k.container.start();
            try {
                Container.ExecResult r = k.container.execInContainer("bash", "-c",
                        "TLS_DIR=/run/secrets/admin KAFKA_ADMIN_PASSWORD=" + password("kafka-admin")
                                + " /etc/mini-switch/kafka/init.sh localhost:9095");
                if (r.getExitCode() != 0) {
                    throw new IllegalStateException("kafka-init fallo: " + r.getStderr());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return k;
        }

        public String bootstrapServers() {
            return "localhost:" + port;
        }

        /**
         * Propiedades de cliente Kafka (sin Spring) con el certificado {@code who} y el usuario SCRAM {@code user} (con
         * su contrasena de prueba): para el codigo de los tests, incluidos los negativos (certificado de uno y usuario
         * de otro).
         */
        public Map<String, Object> clientProperties(TestPki.Material who, String user) {
            return Map.of("bootstrap.servers", bootstrapServers(), "security.protocol", "SASL_SSL",
                    "sasl.mechanism", "SCRAM-SHA-512",
                    "sasl.jaas.config", "org.apache.kafka.common.security.scram.ScramLoginModule required username=\""
                            + user + "\" password=\"" + password(user) + "\";",
                    "ssl.keystore.type", "PEM", "ssl.keystore.location", who.bundle().toString(),
                    "ssl.truststore.type", "PEM", "ssl.truststore.location", pki.servicesCa().toString());
        }

        /** Propiedades Spring de un servicio para este broker: bootstrap + su contrasena SCRAM. */
        public Map<String, String> springProperties(String service) {
            return Map.of("spring.kafka.bootstrap-servers", bootstrapServers(), "switch.kafka.password",
                    password(service));
        }

        public GenericContainer<?> container() {
            return container;
        }

        @Override
        public void close() {
            container.stop();
        }
    }

    // ------------------------------------------------------------------------------------------------- utilidades

    /** Busca un archivo del repo subiendo desde el directorio de trabajo (Maven corre cada modulo en el suyo). */
    static Path repoFile(String relative) {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path d = dir; d != null; d = d.getParent()) {
            Path candidate = d.resolve(relative);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no se encontro " + relative + " subiendo desde " + dir);
    }

    private static int freePort() {
        // Solo reserva un puerto libre: no lleva trafico.
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

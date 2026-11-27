package dev.miniswitch.tls.testing;

import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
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

    public static final String KAFKA_IMAGE = "apache/kafka:3.9.1";
    public static final String POSTGRES_IMAGE = "postgres:17-alpine";

    private TlsContainers() {
    }

    // ------------------------------------------------------------------------------------------------- Postgres

    /** Postgres que solo acepta TLS 1.3 (pg_hba rechaza todo {@code hostnossl}); certificado svc/postgres. */
    @SuppressWarnings("resource")
    public static PostgreSQLContainer<?> postgres(TestPki pki, String database) {
        TestPki.Material m = pki.service("postgres");
        Path dir = repoFile("deploy/compose/postgres");
        return new PostgreSQLContainer<>(POSTGRES_IMAGE).withDatabaseName(database)
                .withCopyFileToContainer(MountableFile.forHostPath(m.cert()), "/run/secrets/tls/cert.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(m.key()), "/run/secrets/tls/key.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("tls-entrypoint.sh"), 0755),
                        "/etc/mini-switch/postgres/tls-entrypoint.sh")
                .withCopyFileToContainer(MountableFile.forHostPath(dir.resolve("pg_hba.conf")),
                        "/etc/mini-switch/postgres/pg_hba.conf")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("/etc/mini-switch/postgres/tls-entrypoint.sh"))
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
    }

    /** URL JDBC con {@code sslmode=verify-full} contra la CA de servicios de la PKI de prueba. */
    public static String jdbcUrl(PostgreSQLContainer<?> pg, TestPki pki) {
        String url = pg.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "sslmode=verify-full&sslrootcert="
                + pki.servicesCa().toAbsolutePath().toString().replace('\\', '/');
    }

    // ------------------------------------------------------------------------------------------------- Kafka

    /** Kafka con TLS, certificado de cliente obligatorio y las ACL del switch ({@code kafka/init.sh}). */
    public static final class Kafka implements AutoCloseable {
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
            // Dos listeners SSL: el de afuera (anunciado en el puerto fijo del host) y uno interno para kafka-init,
            // que corre dentro del contenedor.
            container = new GenericContainer<>(KAFKA_IMAGE)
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
                            "--override", "listeners=SSL://:9092,INTERNAL://:9094,CONTROLLER://localhost:9093",
                            "--override", "advertised.listeners=SSL://localhost:" + port + ",INTERNAL://localhost:9094",
                            "--override", "listener.security.protocol.map=SSL:SSL,INTERNAL:SSL,CONTROLLER:SSL")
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
                        "TLS_DIR=/run/secrets/admin /etc/mini-switch/kafka/init.sh localhost:9094");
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

        /** Propiedades de cliente Kafka (sin Spring) con la identidad dada: para el codigo de los tests. */
        public Map<String, Object> clientProperties(TestPki.Material who) {
            return Map.of("bootstrap.servers", bootstrapServers(), "security.protocol", "SSL",
                    "ssl.keystore.type", "PEM", "ssl.keystore.location", who.bundle().toString(),
                    "ssl.truststore.type", "PEM", "ssl.truststore.location", pki.servicesCa().toString());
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

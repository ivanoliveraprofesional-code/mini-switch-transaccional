package dev.miniswitch.tls.testing;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

/**
 * aws-emulator para los tests (M6, ADR 0035), con la <b>misma imagen</b> que usa {@code scripts/aws.sh}
 * ({@code deploy/aws-emulator/Dockerfile}; si no esta construida, se construye). Autenticacion SigV4 encendida: las
 * credenciales y la CA del certificado se generan en cada arranque y se copian del contenedor. <b>Solo tests.</b>
 */
public final class AwsEmulator implements AutoCloseable {

    public static final String IMAGE = "mini-switch/aws-emulator:local";
    public static final String REGION = "us-east-1";
    private static final int PORT = 9297;
    private static final String HOME = "/home/emulator/.aws/emulator/" + PORT + "/";

    private final GenericContainer<?> container;
    private final Path caBundle;
    private final String accessKeyId;
    private final String secretAccessKey;

    private AwsEmulator(GenericContainer<?> container, Path caBundle, String accessKeyId, String secretAccessKey) {
        this.container = container;
        this.caBundle = caBundle;
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
    }

    @SuppressWarnings("resource")
    public static AwsEmulator start() {
        GenericContainer<?> c = new GenericContainer<>(image()).withCommand("-p", String.valueOf(PORT))
                .withExposedPorts(PORT).withEnv("EMULATOR_TELEMETRY", "off")
                .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(1024L * 1024 * 1024))
                .waitingFor(Wait.forHttps("/__admin/health").allowInsecure().forPort(PORT)
                        .withStartupTimeout(Duration.ofMinutes(2)));
        c.start();
        try {
            // bajo target/ del modulo (no el tmp compartido del sistema): las credenciales son de este test
            Path base = Files.createDirectories(Path.of("target", "aws-emulator"));
            Path dir = Files.createTempDirectory(base, "run");
            Path ca = dir.resolve("ca.pem");
            c.copyFileFromContainer(HOME + "ca.pem", ca.toString());
            Properties creds = new Properties();
            c.copyFileFromContainer(HOME + "emulator_credentials",
                    in -> {
                        creds.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
                        return null;
                    });
            return new AwsEmulator(c, ca, creds.getProperty("aws_access_key_id").trim(),
                    creds.getProperty("aws_secret_access_key").trim());
        } catch (IOException e) {
            c.stop();
            throw new UncheckedIOException(e);
        }
    }

    private static java.util.concurrent.Future<String> image() {
        try {
            DockerClientFactory.instance().client().inspectImageCmd(IMAGE).exec();
            return java.util.concurrent.CompletableFuture.completedFuture(IMAGE);
        } catch (com.github.dockerjava.api.exception.NotFoundException e) {
            return new ImageFromDockerfile(IMAGE, false)
                    .withDockerfile(TlsContainers.repoFile("deploy/aws-emulator/Dockerfile"));
        }
    }

    /** {@code https://127.0.0.1:<puerto>}: con la IP, no {@code localhost} (el SDK pondria el bucket en el host). */
    public URI endpoint() {
        return URI.create("https://127.0.0.1:" + container.getMappedPort(PORT));
    }

    public Path caBundle() {
        return caBundle;
    }

    public String accessKeyId() {
        return accessKeyId;
    }

    public String secretAccessKey() {
        return secretAccessKey;
    }

    public GenericContainer<?> container() {
        return container;
    }

    @Override
    public void close() {
        container.stop();
    }
}

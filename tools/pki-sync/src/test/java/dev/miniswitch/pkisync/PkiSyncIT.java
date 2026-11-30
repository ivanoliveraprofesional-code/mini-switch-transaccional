package dev.miniswitch.pkisync;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.tls.testing.AwsEmulator;
import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.testcontainers.DockerClientFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** pki-sync completo (Spring) contra aws-emulator: el CRL de S3 (como lo publica ACM Private CA) y el secreto TLS. */
class PkiSyncIT {

    static AwsEmulator aws;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        aws = AwsEmulator.start();
    }

    @AfterAll
    static void stop() {
        if (aws != null) {
            aws.close();
        }
    }

    static byte[] der(Path pem) throws Exception {
        String s = Files.readString(pem);
        int i = s.indexOf("-----BEGIN X509 CRL-----");
        int j = s.indexOf("-----END X509 CRL-----", i);
        return Base64.getMimeDecoder().decode(s.substring(i + "-----BEGIN X509 CRL-----".length(), j));
    }

    @Test
    void conElSecretoYElCrlDeS3QuedaListoYDejaLosArchivos() throws Exception {
        Path dir = Files.createDirectories(Path.of("target", "pki-sync-it"));
        Path run = Files.createTempDirectory(dir, "run");
        TestPki pki = TestPki.create(run.resolve("ca"));
        var s3 = new AwsClients(AwsEmulator.REGION, aws.endpoint(), aws.caBundle(), StaticCredentialsProvider.create(
                AwsBasicCredentials.create(aws.accessKeyId(), aws.secretAccessKey()))).s3();
        s3.createBucket(r -> r.bucket("crl-it"));
        String ca1 = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/11111111-aaaa";
        String ca2 = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/22222222-bbbb";
        byte[] crl = der(pki.crl());
        s3.putObject(r -> r.bucket("crl-it").key("crl/11111111-aaaa.crl"), RequestBody.fromBytes(crl));
        s3.putObject(r -> r.bucket("crl-it").key("crl/22222222-bbbb.crl"), RequestBody.fromBytes(crl));

        TestPki.Material gw = pki.service("acquirer-gateway");
        String tls = JsonMapper.builder().build().writeValueAsString(Map.of("cert", Files.readString(gw.cert()),
                "key", Files.readString(gw.key()), "ca", Files.readString(gw.ca()),
                "terminalCa", Files.readString(gw.terminalCa())));

        System.setProperty("aws.accessKeyId", aws.accessKeyId());
        System.setProperty("aws.secretAccessKey", aws.secretAccessKey());
        try (var ctx = new SpringApplication(PkiSyncApplication.class).run(
                // switch-tls esta solo en el classpath de test (PkiSyncTest lo usa para leer el material)
                "--switch.tls.enabled=false", "--management.server.port=0", "--pki-sync.tls-json=" + tls,
                "--pki-sync.tls-dir=" + run.resolve("tls"), "--pki-sync.crl-file=" + run.resolve("crl/crl.pem"),
                "--pki-sync.crl-bucket=crl-it", "--pki-sync.ca-arns=" + ca1 + "," + ca2,
                "--switch.aws.endpoint=" + aws.endpoint(), "--switch.aws.ca-bundle=" + aws.caBundle(),
                "--switch.aws.region=" + AwsEmulator.REGION)) {
            assertThat(run.resolve("tls/cert.pem")).hasSameTextualContentAs(gw.cert());
            String pem = Files.readString(run.resolve("crl/crl.pem"));
            assertThat(pem.split("-----BEGIN X509 CRL-----", -1)).hasSize(3); // las dos CA
            var health = ctx.getBean(HealthEndpoint.class).healthForPath("readiness");
            assertThat(String.valueOf(health.getStatus())).isEqualTo("UP");
            ctx.getBean(PkiSyncApplication.Refresher.class).refresh(); // la renovacion periodica no rompe nada
            assertThat(ctx.getBean(PkiSync.class).ready()).isTrue();
        } finally {
            System.clearProperty("aws.accessKeyId");
            System.clearProperty("aws.secretAccessKey");
        }
    }
}

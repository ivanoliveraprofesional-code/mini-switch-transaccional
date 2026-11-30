package dev.miniswitch.recon.adapter;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.tls.testing.AwsEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Spec M6-aws A4-A6: el archivo de clearing en S3 con Object Lock COMPLIANCE (aws-emulator). */
class S3FileSinkIT {

    static AwsEmulator aws;
    static S3Client s3;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        aws = AwsEmulator.start();
        s3 = new AwsClients(AwsEmulator.REGION, aws.endpoint(), aws.caBundle(), StaticCredentialsProvider.create(
                AwsBasicCredentials.create(aws.accessKeyId(), aws.secretAccessKey()))).s3();
    }

    @AfterAll
    static void stop() {
        if (aws != null) {
            aws.close();
        }
    }

    static String lockedBucket(String name) {
        s3.createBucket(r -> r.bucket(name).objectLockEnabledForBucket(true));
        s3.putBucketVersioning(r -> r.bucket(name).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        s3.putObjectLockConfiguration(r -> r.bucket(name).objectLockConfiguration(c -> c
                .objectLockEnabled(ObjectLockEnabled.ENABLED)
                .rule(rule -> rule.defaultRetention(d -> d.mode(ObjectLockRetentionMode.COMPLIANCE).days(7)))));
        return name;
    }

    @Test
    void a4_elArchivoQuedaRetenidoEnComplianceConSuSha256YNoSeBorra() throws Exception {
        String bucket = lockedBucket("clearing-a4");
        var sink = new S3FileSink(s3, bucket);
        assertThat(sink.verify()).isEqualTo(7);
        String content = "HEADER,fecha=2026-11-29\n1,ATM00001,000001,5000\nTRAILER,count=1,total_minor=5000\n";
        sink.write("clearing-20261129.csv", content);

        String key = S3FileSink.PREFIX + "clearing-20261129.csv";
        var head = s3.headObject(r -> r.bucket(bucket).key(key).checksumMode(ChecksumMode.ENABLED));
        assertThat(head.objectLockMode()).hasToString("COMPLIANCE");
        assertThat(head.objectLockRetainUntilDate()).isAfter(java.time.Instant.now().plus(java.time.Duration.ofDays(6)));
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
        assertThat(head.checksumSHA256()).isEqualTo(Base64.getEncoder().encodeToString(sha));
        assertThat(s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asUtf8String()).isEqualTo(content);

        String version = head.versionId();
        assertThatThrownBy(() -> s3.deleteObject(r -> r.bucket(bucket).key(key).versionId(version)))
                .isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(403));
        assertThatThrownBy(() -> s3.deleteObject(r -> r.bucket(bucket).key(key).versionId(version)
                .bypassGovernanceRetention(true)))
                .isInstanceOfSatisfying(S3Exception.class, e -> assertThat(e.statusCode()).isEqualTo(403));
    }

    @Test
    void a5_reCorrerElDiaDejaDosVersionesRetenidas() {
        String bucket = lockedBucket("clearing-a5");
        var sink = new S3FileSink(s3, bucket);
        sink.write("clearing-20261128.csv", "primera corrida\n");
        sink.write("clearing-20261128.csv", "segunda corrida\n");

        var versions = s3.listObjectVersions(r -> r.bucket(bucket).prefix(S3FileSink.PREFIX)).versions();
        assertThat(versions).hasSize(2);
        for (var v : versions) {
            var h = s3.headObject(r -> r.bucket(bucket).key(v.key()).versionId(v.versionId()));
            assertThat(h.objectLockMode()).hasToString("COMPLIANCE");
        }
        assertThat(s3.getObjectAsBytes(r -> r.bucket(bucket).key(S3FileSink.PREFIX + "clearing-20261128.csv"))
                .asUtf8String()).isEqualTo("segunda corrida\n");
    }

    @Test
    void a6_sinObjectLockComplianceNoArranca() {
        s3.createBucket(r -> r.bucket("clearing-sin-lock"));
        assertThatThrownBy(() -> new S3FileSink(s3, "clearing-sin-lock").verify())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("versionado");

        s3.createBucket(r -> r.bucket("clearing-governance").objectLockEnabledForBucket(true));
        s3.putBucketVersioning(r -> r.bucket("clearing-governance")
                .versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        s3.putObjectLockConfiguration(r -> r.bucket("clearing-governance").objectLockConfiguration(c -> c
                .objectLockEnabled(ObjectLockEnabled.ENABLED)
                .rule(rule -> rule.defaultRetention(d -> d.mode(ObjectLockRetentionMode.GOVERNANCE).days(7)))));
        assertThatThrownBy(() -> new S3FileSink(s3, "clearing-governance").verify())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("COMPLIANCE");

        // la configuracion del servicio llama a verify() al crear el bean: sin la garantia, no hay contexto
        assertThatThrownBy(() -> new dev.miniswitch.recon.config.ReconConfiguration().fileSink("/tmp/no-usado",
                "clearing-sin-lock", AwsEmulator.REGION, aws.endpoint().toString(), aws.caBundle().toString()))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> new S3FileSink(s3, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new S3FileSink(s3, "clearing-a5").write("../x", "y"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

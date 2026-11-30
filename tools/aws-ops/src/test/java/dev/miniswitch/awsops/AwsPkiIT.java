package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.RevocationList;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.AwsEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.CertificateAuthorityType;
import software.amazon.awssdk.services.acmpca.model.KeyAlgorithm;
import software.amazon.awssdk.services.acmpca.model.RevocationReason;
import software.amazon.awssdk.services.acmpca.model.S3ObjectAcl;
import software.amazon.awssdk.services.acmpca.model.SigningAlgorithm;
import software.amazon.awssdk.services.acmpca.model.ValidityPeriodType;
import software.amazon.awssdk.services.s3.S3Client;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spec M6-aws A7: certificados de ACM Private CA (aws-emulator) con la identidad SPIFFE pedida, aceptados por
 * {@code switch-tls} en un handshake mTLS real; uno revocado aparece en el CRL publicado en S3.
 */
class AwsPkiIT {

    static final String CRL_BUCKET = "mini-switch-pki-crl";

    static AwsEmulator aws;
    static AcmPcaClient pca;
    static S3Client s3;
    static AwsPki pki;
    static String servicesCa;
    static String terminalsCa;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        aws = AwsEmulator.start();
        var clients = new AwsClients(AwsEmulator.REGION, aws.endpoint(), aws.caBundle(), StaticCredentialsProvider
                .create(AwsBasicCredentials.create(aws.accessKeyId(), aws.secretAccessKey())));
        pca = clients.configure(AcmPcaClient.builder()).build();
        s3 = clients.s3();
        s3.createBucket(r -> r.bucket(CRL_BUCKET));
        pki = new AwsPki(pca, s3);
        servicesCa = rootCa("mini-switch services CA");
        terminalsCa = rootCa("mini-switch terminals CA");
    }

    /** Lo que hace el Terraform (deploy/terraform/pki.tf): CA raiz EC P-256 instalada, CRL en S3. */
    static String rootCa(String cn) {
        String arn = pca.createCertificateAuthority(r -> r.certificateAuthorityType(CertificateAuthorityType.ROOT)
                .certificateAuthorityConfiguration(c -> c.keyAlgorithm(KeyAlgorithm.EC_PRIME256_V1)
                        .signingAlgorithm(SigningAlgorithm.SHA256_WITHECDSA).subject(s -> s.commonName(cn)))
                .revocationConfiguration(rc -> rc.crlConfiguration(crl -> crl.enabled(true).expirationInDays(7)
                        // el bucket no admite ACL (como debe ser): sin esto la CA no puede escribir el CRL
                        .s3BucketName(CRL_BUCKET).s3ObjectAcl(S3ObjectAcl.BUCKET_OWNER_FULL_CONTROL))))
                .certificateAuthorityArn();
        pca.waiter().waitUntilCertificateAuthorityCSRCreated(r -> r.certificateAuthorityArn(arn));
        String csr = pca.getCertificateAuthorityCsr(r -> r.certificateAuthorityArn(arn)).csr();
        String cert = pca.issueCertificate(r -> r.certificateAuthorityArn(arn)
                .csr(SdkBytes.fromUtf8String(csr)).signingAlgorithm(SigningAlgorithm.SHA256_WITHECDSA)
                .templateArn("arn:aws:acm-pca:::template/RootCACertificate/V1")
                .validity(v -> v.type(ValidityPeriodType.YEARS).value(1L))).certificateArn();
        pca.waiter().waitUntilCertificateIssued(r -> r.certificateAuthorityArn(arn).certificateArn(cert));
        String pem = pca.getCertificate(r -> r.certificateAuthorityArn(arn).certificateArn(cert)).certificate();
        pca.importCertificateAuthorityCertificate(r -> r.certificateAuthorityArn(arn)
                .certificate(SdkBytes.fromUtf8String(pem)));
        return arn;
    }

    @AfterAll
    static void stop() {
        if (aws != null) {
            aws.close();
        }
    }

    static TlsMaterial material(Path dir) {
        return TlsMaterial.load(dir.resolve("cert.pem"), dir.resolve("key.pem"), dir.resolve("ca.pem"),
                dir.resolve("terminal-ca.pem"));
    }

    @Test
    void a7_losCertificadosDeLaCaPrivadaTienenSuIdentidadYSwitchTlsLosAcepta() throws Exception {
        Path out = Files.createTempDirectory("aws-pki");
        String sCa = pki.caCertificate(servicesCa);
        String tCa = pki.caCertificate(terminalsCa);
        AwsPki.Issued qr = pki.issue(servicesCa, "svc/qr-service", "qr-service", List.of("qr-service", "localhost"), 30);
        AwsPki.Issued atm = pki.issue(terminalsCa, "terminal/ATM00001", "ATM00001", List.of("localhost"), 90);
        AwsPki.Issued db = pki.issue(servicesCa, "svc/keycloak", "keycloak_owner", List.of("localhost"), 30);
        AwsPki.write(out.resolve("qr-service"), qr, sCa, tCa);
        AwsPki.write(out.resolve("ATM00001"), atm, sCa, tCa);
        AwsPki.write(out.resolve("keycloak/db/keycloak_owner"), db, sCa, tCa);
        assertThat(out.resolve("keycloak/db/keycloak_owner/key.pk8")).exists();
        assertThat(db.certificate().getSubjectX500Principal().getName()).isEqualTo("CN=keycloak_owner");

        TlsMaterial server = material(out.resolve("qr-service"));
        TlsMaterial terminal = material(out.resolve("ATM00001"));
        assertThat(server.verifier().identify(new X509Certificate[]{qr.certificate()}))
                .contains(PeerIdentity.service("qr-service"));
        assertThat(server.verifier().identify(new X509Certificate[]{atm.certificate()}))
                .contains(PeerIdentity.terminal("ATM00001"));
        // un svc/... firmado por la CA de terminales no tiene identidad
        AwsPki.Issued impostor = pki.issue(terminalsCa, "svc/clearing-recon", "clearing-recon", List.of(), 30);
        assertThat(server.verifier().identify(new X509Certificate[]{impostor.certificate()})).isEmpty();

        // handshake mTLS real: qr-service (servidor, CA de terminales) <- ATM00001 (cliente)
        try (SSLServerSocket ss = (SSLServerSocket) server.sslContext(TlsMaterial.Trust.TERMINALS)
                .getServerSocketFactory().createServerSocket(0)) {
            ss.setNeedClientAuth(true);
            var seen = CompletableFuture.supplyAsync(() -> {
                try (SSLSocket s = (SSLSocket) ss.accept()) {
                    s.startHandshake();
                    return server.verifier().identify(s.getSession().getPeerCertificates());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            try (SSLSocket c = (SSLSocket) terminal.sslContext(TlsMaterial.Trust.SERVICES).getSocketFactory()
                    .createSocket("localhost", ss.getLocalPort())) {
                c.startHandshake();
                assertThat(c.getSession().getProtocol()).isEqualTo("TLSv1.3");
                assertThat(server.verifier().identify(c.getSession().getPeerCertificates()))
                        .contains(PeerIdentity.service("qr-service"));
            }
            assertThat(seen.get(10, TimeUnit.SECONDS)).contains(PeerIdentity.terminal("ATM00001"));
        }
    }

    @Test
    void a7_unCertificadoRevocadoApareceEnElCrlYPierdeLaIdentidad() throws Exception {
        AwsPki.Issued atm = pki.issue(terminalsCa, "terminal/ATM00002", "ATM00002", List.of("localhost"), 90);
        AwsPki.Issued sano = pki.issue(terminalsCa, "terminal/ATM00003", "ATM00003", List.of("localhost"), 90);
        pki.revoke(terminalsCa, atm.certificate(), RevocationReason.KEY_COMPROMISE);

        Path crl = Files.createTempFile("crl", ".pem");
        X509Certificate sCa = AwsPki.parse(pki.caCertificate(servicesCa));
        X509Certificate tCa = AwsPki.parse(pki.caCertificate(terminalsCa));
        // la CA re-publica el CRL en S3 despues de revocar (asincrono, como en AWS): se espera a que aparezca
        RevocationList list = null;
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            try {
                Files.writeString(crl, pki.crlPem(CRL_BUCKET, List.of(servicesCa, terminalsCa)));
                list = RevocationList.load(crl, List.of(sCa, tCa), Clock.systemUTC());
                if (list.isRevoked(atm.certificate())) {
                    break;
                }
            } catch (software.amazon.awssdk.services.s3.model.NoSuchKeyException e) {
                // todavia no publico el de alguna CA
            }
            Thread.sleep(2_000);
        }
        assertThat(list).isNotNull();
        assertThat(list.isRevoked(atm.certificate())).isTrue();
        assertThat(list.isRevoked(sano.certificate())).isFalse();
        assertThat(list.stale()).isFalse();

        var verifier = new dev.miniswitch.tls.IdentityVerifier(sCa, tCa, list);
        assertThat(verifier.identify(new X509Certificate[]{atm.certificate()})).isEmpty();
        assertThat(verifier.identify(new X509Certificate[]{sano.certificate()}))
                .contains(PeerIdentity.terminal("ATM00003"));
    }
}

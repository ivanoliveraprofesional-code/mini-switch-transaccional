package dev.miniswitch.aws;

import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.sts.StsClient;

import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Configuracion de los clientes AWS (M6): sin red; contra el emulador lo prueban los IT de cada servicio. */
class AwsClientsTest {

    @TempDir
    Path dir;

    @Test
    void sinEndpointNiCaSonLosDeAws() {
        AwsClients c = AwsClients.of("us-east-1", "", " ");
        assertThat(c.endpoint()).isNull();
        assertThat(c.caBundle()).isNull();
        try (var kms = c.kms(); var s3 = c.s3()) {
            assertThat(kms.serviceClientConfiguration().endpointOverride()).isEmpty();
            assertThat(s3.serviceClientConfiguration().endpointOverride()).isEmpty();
        }
    }

    @Test
    void conEndpointSeUsaElDelEmuladorYSuCa() throws Exception {
        TestPki pki = TestPki.create(dir.resolve("pki"));
        AwsClients c = new AwsClients("us-east-1", URI.create("https://127.0.0.1:9297"), pki.servicesCa(),
                StaticCredentialsProvider.create(AwsBasicCredentials.create("EMULATORTEST", "secreto")));
        try (var kms = c.kms(); var s3 = c.s3(); var sts = c.configure(StsClient.builder()).build()) {
            assertThat(kms.serviceClientConfiguration().endpointOverride()).contains(URI.create("https://127.0.0.1:9297"));
            assertThat(s3.serviceClientConfiguration().endpointOverride()).isPresent();
            assertThat(sts.serviceClientConfiguration().region().id()).isEqualTo("us-east-1");
        }
        var managers = AwsClients.trustManagers(pki.servicesCa()).trustManagers();
        assertThat(((X509TrustManager) managers[0]).getAcceptedIssuers()).hasSize(1);
    }

    @Test
    void unaRegionVaciaOUnaCaInvalidaNoArrancan() throws Exception {
        assertThatThrownBy(() -> AwsClients.of(" ", null, null)).isInstanceOf(IllegalArgumentException.class);
        Path vacio = Files.writeString(dir.resolve("vacio.pem"), "");
        assertThatThrownBy(() -> AwsClients.trustManagers(vacio)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AwsClients.trustManagers(dir.resolve("no-existe.pem")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CA de AWS");
    }
}

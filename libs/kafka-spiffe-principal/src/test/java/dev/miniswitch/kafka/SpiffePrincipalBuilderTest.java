package dev.miniswitch.kafka;

import dev.miniswitch.tls.testing.TestPki;
import org.apache.kafka.common.security.auth.KafkaPrincipal;
import org.apache.kafka.common.security.auth.PlaintextAuthenticationContext;
import org.apache.kafka.common.security.auth.SaslAuthenticationContext;
import org.apache.kafka.common.security.auth.SecurityProtocol;
import org.apache.kafka.common.security.auth.SslAuthenticationContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.security.sasl.SaslServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR 0018 etapa 3: el principal de Kafka exige certificado y usuario SCRAM del mismo servicio. */
class SpiffePrincipalBuilderTest {

    @TempDir
    Path dir;
    TestPki pki;
    final SpiffePrincipalBuilder builder = new SpiffePrincipalBuilder();
    final InetAddress client = InetAddress.getLoopbackAddress();

    @BeforeEach
    void setUp() {
        pki = TestPki.create(dir);
    }

    SSLSession session(TestPki.Material who) throws Exception {
        SSLSession s = mock(SSLSession.class);
        try (InputStream in = Files.newInputStream(who.cert())) {
            Certificate c = CertificateFactory.getInstance("X.509").generateCertificate(in);
            when(s.getPeerCertificates()).thenReturn(new Certificate[] {c});
        }
        return s;
    }

    SaslAuthenticationContext sasl(String user, SSLSession session) {
        SaslServer server = mock(SaslServer.class);
        when(server.getAuthorizationID()).thenReturn(user);
        return new SaslAuthenticationContext(server, SecurityProtocol.SASL_SSL, client, "SASL_SSL",
                Optional.ofNullable(session));
    }

    @Test
    void certificadoYUsuarioScramDelMismoServicioDanSuPrincipal() throws Exception {
        assertThat(builder.build(sasl("acquirer-gateway", session(pki.service("acquirer-gateway")))))
                .isEqualTo(new KafkaPrincipal(KafkaPrincipal.USER_TYPE, "acquirer-gateway"));
        assertThat(builder.build(sasl("kafka-admin", session(pki.service("kafka-admin")))).getName())
                .isEqualTo("kafka-admin");
    }

    @Test
    void laContrasenaDeUnServicioConElCertificadoDeOtroNoDaPermisos() throws Exception {
        assertThat(builder.build(sasl("switch-router", session(pki.service("acquirer-gateway")))))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
        assertThat(builder.build(sasl("acquirer-gateway", session(pki.service("switch-router")))))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
    }

    @Test
    void sinCertificadoOSinIdentidadNoHayPrincipal() throws Exception {
        assertThat(builder.build(sasl("acquirer-gateway", null))).isEqualTo(KafkaPrincipal.ANONYMOUS);
        assertThat(builder.build(sasl("noid-x", session(pki.serviceWithoutIdentity("x")))))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
        SSLSession unverified = mock(SSLSession.class);
        when(unverified.getPeerCertificates()).thenThrow(new SSLPeerUnverifiedException("sin certificado"));
        assertThat(builder.build(sasl("acquirer-gateway", unverified))).isEqualTo(KafkaPrincipal.ANONYMOUS);
        assertThat(builder.build(sasl(null, session(pki.service("acquirer-gateway")))))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
    }

    @Test
    void unaTerminalNoEsUnServicioAunqueSeLlameIgual() throws Exception {
        // (el broker ademas no confia en la CA de terminales: esto es defensa en profundidad)
        assertThat(builder.build(sasl("ATM00001", session(pki.terminal("ATM00001")))))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
    }

    @Test
    void nadieSeHacePasarPorElBrokerConScram() throws Exception {
        assertThat(builder.build(sasl("kafka", session(pki.service("kafka"))))).isEqualTo(KafkaPrincipal.ANONYMOUS);
    }

    @Test
    void enLosListenersSoloTlsSoloEntraElBroker() throws Exception {
        assertThat(builder.build(new SslAuthenticationContext(session(pki.service("kafka")), client, "BROKER")))
                .isEqualTo(new KafkaPrincipal(KafkaPrincipal.USER_TYPE, "kafka"));
        assertThat(builder.build(new SslAuthenticationContext(session(pki.service("acquirer-gateway")), client,
                "BROKER"))).as("un servicio no se saltea SCRAM por el listener entre brokers")
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
        assertThat(builder.build(new PlaintextAuthenticationContext(client, "PLAINTEXT")))
                .isEqualTo(KafkaPrincipal.ANONYMOUS);
    }

    @Test
    void elPrincipalSeSerializaComoElEstandar() {
        KafkaPrincipal p = new KafkaPrincipal(KafkaPrincipal.USER_TYPE, "switch-router");
        assertThat(builder.deserialize(builder.serialize(p))).isEqualTo(p);
    }
}

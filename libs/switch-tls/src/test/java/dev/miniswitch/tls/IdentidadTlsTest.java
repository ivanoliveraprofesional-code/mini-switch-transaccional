package dev.miniswitch.tls;

import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Identidad SPIFFE por CA (ADR 0018): quien firma importa tanto como lo que dice el certificado. */
class IdentidadTlsTest {

    @TempDir
    static Path dir;
    static TestPki pki;
    static IdentityVerifier verifier;

    @BeforeAll
    static void pki() {
        pki = TestPki.create(dir);
        TestPki.Material router = pki.service("switch-router");
        verifier = TlsMaterial.load(router.cert(), router.key(), router.ca(), router.terminalCa()).verifier();
    }

    static Optional<PeerIdentity> identify(TestPki.Material m) throws Exception {
        try (var in = Files.newInputStream(m.cert())) {
            Certificate[] chain = CertificateFactory.getInstance("X.509").generateCertificates(in)
                    .toArray(Certificate[]::new);
            return verifier.identify(chain);
        }
    }

    @Test
    void unServicioFirmadoPorLaCaDeServiciosTieneSuIdentidad() throws Exception {
        assertThat(identify(pki.service("qr-service"))).contains(PeerIdentity.service("qr-service"));
    }

    @Test
    void unaTerminalFirmadaPorLaCaDeTerminalesTieneSuIdentidad() throws Exception {
        assertThat(identify(pki.terminal("ATM00001"))).contains(PeerIdentity.terminal("ATM00001"));
    }

    @Test
    void unCertificadoDeTerminalQueDiceSerUnServicioNoTieneIdentidad() throws Exception {
        assertThat(identify(pki.serviceSignedByTerminalCa("issuer-authorizer"))).isEmpty();
    }

    @Test
    void unCertificadoVencidoOSinSanUriNoTieneIdentidad() throws Exception {
        assertThat(identify(pki.expiredService("switch-router"))).isEmpty();
        assertThat(identify(pki.serviceWithoutIdentity("switch-router"))).isEmpty();
    }

    @Test
    void sinCadenaNoHayIdentidad() {
        assertThat(verifier.identify(null)).isEmpty();
        assertThat(verifier.identify(new Certificate[0])).isEmpty();
    }

    @Test
    void soloSeAceptanUrisDeEsteDominioDeConfianza() {
        assertThat(PeerIdentity.fromUri("spiffe://mini-switch.local/svc/switch-router"))
                .contains(PeerIdentity.service("switch-router"));
        assertThat(PeerIdentity.fromUri("spiffe://otro.dominio/svc/switch-router")).isEmpty();
        assertThat(PeerIdentity.fromUri("spiffe://mini-switch.local/svc/../admin")).isEmpty();
        assertThat(PeerIdentity.fromUri("spiffe://mini-switch.local/admin/root")).isEmpty();
        assertThat(PeerIdentity.fromShort("terminal/ATM00001")).contains(PeerIdentity.terminal("ATM00001"));
        assertThat(PeerIdentity.service("token-vault").uri()).isEqualTo("spiffe://mini-switch.local/svc/token-vault");
    }

    @Test
    void unaClaveQueNoEsPkcs8SeRechazaSinMostrarSuContenido() throws Exception {
        TestPki.Material m = pki.service("token-vault");
        Path sec1 = dir.resolve("sec1.key");
        Files.writeString(sec1, "-----BEGIN EC PRIVATE KEY-----\nTUFURVJJQUxTRUNSRVRP\n-----END EC PRIVATE KEY-----\n");
        assertThatThrownBy(() -> TlsMaterial.load(m.cert(), sec1, m.ca(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PKCS#8")
                .hasMessageNotContaining("TUFURVJJQUxTRUNSRVRP");
    }

    @Test
    void sinCaDeTerminalesNoSePuedeConfiarEnTerminales() {
        TestPki.Material m = pki.service("switch-router");
        TlsMaterial sinTerminales = TlsMaterial.load(m.cert(), m.key(), m.ca(), null);
        assertThatThrownBy(() -> sinTerminales.trustStore(TlsMaterial.Trust.TERMINALS))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sinTerminales.sslContext(TlsMaterial.Trust.SERVICES).getProtocol()).isEqualTo("TLSv1.3");
    }

    @Test
    void unaIdentidadInvalidaNoSePuedeConstruir() {
        assertThatThrownBy(() -> PeerIdentity.service("..")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PeerIdentity.service(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PeerIdentity(null, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThat(PeerIdentity.fromUri(null)).isEmpty();
        assertThat(PeerIdentity.fromShort(null)).isEmpty();
        assertThat(PeerIdentity.terminal("ATM00001").isService("ATM00001")).isFalse();
        assertThat(PeerIdentity.service("ops").isTerminal("ops")).isFalse();
        assertThat(PeerIdentity.terminal("ATM00001")).hasToString("terminal/ATM00001");
    }

    @Test
    void elParserDelSanDevuelveLaIdentidadYLaCaDeServiciosEsObligatoria() throws Exception {
        TestPki.Material m = pki.service("qr-service");
        try (var in = Files.newInputStream(m.cert())) {
            var cert = (java.security.cert.X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            assertThat(IdentityVerifier.sanIdentity(cert)).contains(PeerIdentity.service("qr-service"));
        }
        assertThatThrownBy(() -> new IdentityVerifier(null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void elMaterialRotoSeRechazaConUnMensajeQueNoMuestraContenido(@TempDir Path tmp) throws Exception {
        TestPki.Material m = pki.service("token-vault");
        Path vacio = Files.writeString(tmp.resolve("vacio.crt"), "");
        Path basura = Files.writeString(tmp.resolve("basura.crt"),
                "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n");
        Path dos = Files.writeString(tmp.resolve("dos.crt"),
                Files.readString(m.ca()) + Files.readString(m.terminalCa()));
        Path noKey = Files.writeString(tmp.resolve("rsa.key"),
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n");
        assertThatThrownBy(() -> TlsMaterial.load(tmp.resolve("no-existe.crt"), m.key(), m.ca(), null))
                .isInstanceOf(java.io.UncheckedIOException.class).hasMessageContaining("certificado");
        assertThatThrownBy(() -> TlsMaterial.load(vacio, m.key(), m.ca(), null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TlsMaterial.load(basura, m.key(), m.ca(), null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TlsMaterial.load(m.cert(), m.key(), dos, null))
                .hasMessageContaining("exactamente un certificado");
        assertThatThrownBy(() -> TlsMaterial.load(m.cert(), noKey, m.ca(), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("EC ni RSA");
        assertThatThrownBy(() -> TlsMaterial.load(m.cert(), tmp.resolve("no-existe.key"), m.ca(), null))
                .isInstanceOf(java.io.UncheckedIOException.class);
        TlsMaterial ok = TlsMaterial.load(m.cert(), m.key(), m.ca(), m.terminalCa());
        assertThat(ok.certificate().getSubjectX500Principal().getName()).isEqualTo("CN=token-vault");
        assertThat(ok.keyManagers()).isNotEmpty();
        assertThat(ok.trustStore(TlsMaterial.Trust.SERVICES_AND_TERMINALS).size()).isEqualTo(2);
        assertThat(ok.keyStorePassword()).hasSizeGreaterThan(20)
                .isNotEqualTo(TlsMaterial.load(m.cert(), m.key(), m.ca(), null).keyStorePassword());
    }
}

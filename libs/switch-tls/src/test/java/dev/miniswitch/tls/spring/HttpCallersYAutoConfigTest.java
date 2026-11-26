package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;

/** Identidad del llamador HTTP y arranque de la auto-config: falla cerrada y modo inseguro explicito (ADR 0018). */
class HttpCallersYAutoConfigTest {

    @TempDir
    static Path dir;
    static TestPki pki;

    @BeforeAll
    static void pki() {
        pki = TestPki.create(dir);
    }

    static X509Certificate[] chain(TestPki.Material m) throws Exception {
        try (var in = Files.newInputStream(m.cert())) {
            return CertificateFactory.getInstance("X.509").generateCertificates(in).toArray(X509Certificate[]::new);
        }
    }

    static SwitchTls enabled() {
        TestPki.Material m = pki.service("token-vault");
        return SwitchTls.enabled(TlsMaterial.load(m.cert(), m.key(), m.ca(), m.terminalCa()), "token-vault");
    }

    @Test
    void conTlsLaIdentidadSaleSoloDelCertificadoNuncaDelHeader() throws Exception {
        HttpCallers callers = new HttpCallers(enabled());
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Caller", "acquirer-gateway");
        assertThat(callers.of(req)).as("sin certificado, el header no vale nada").isEmpty();
        req.setAttribute("jakarta.servlet.request.X509Certificate", chain(pki.service("acquirer-gateway")));
        assertThat(callers.of(req)).contains(PeerIdentity.service("acquirer-gateway"));
        assertThat(callers.isService(req, "issuer-authorizer", "acquirer-gateway")).isTrue();
        assertThat(callers.isService(req, "issuer-authorizer")).isFalse();
        assertThat(callers.isTerminal(req, "ATM00001")).isFalse();

        MockHttpServletRequest terminal = new MockHttpServletRequest();
        terminal.setAttribute("jakarta.servlet.request.X509Certificate", chain(pki.terminal("ATM00001")));
        assertThat(callers.isTerminal(terminal, "ATM00001")).isTrue();
        assertThat(callers.isTerminal(terminal, "ATM00002")).isFalse();

        MockHttpServletRequest forged = new MockHttpServletRequest();
        forged.setAttribute("jakarta.servlet.request.X509Certificate",
                chain(pki.serviceSignedByTerminalCa("acquirer-gateway")));
        assertThat(callers.of(forged)).isEmpty();
        assertThat(callers.isService(forged, "acquirer-gateway")).isFalse();
    }

    @Test
    void enModoInseguroLaIdentidadEsElHeaderYSeValida() {
        HttpCallers callers = new HttpCallers(SwitchTls.insecure("token-vault"));
        assertThat(callers.of(withHeader("svc/qr-service"))).contains(PeerIdentity.service("qr-service"));
        assertThat(callers.of(withHeader("qr-service"))).contains(PeerIdentity.service("qr-service"));
        assertThat(callers.of(withHeader("terminal/ATM00001"))).contains(PeerIdentity.terminal("ATM00001"));
        assertThat(callers.of(withHeader("svc/../admin"))).isEmpty();
        assertThat(callers.of(withHeader("no es un nombre"))).isEmpty();
        assertThat(callers.of(withHeader(" "))).isEmpty();
        assertThat(callers.of(new MockHttpServletRequest())).isEmpty();
        assertThat(callers.isService(new MockHttpServletRequest(), "qr-service")).isFalse();
    }

    static MockHttpServletRequest withHeader(String value) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.addHeader(HttpCallers.INSECURE_HEADER, value);
        return r;
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SwitchTlsAutoConfiguration.class))
            .withPropertyValues("spring.application.name=qr-service");

    @Test
    void sinMaterialYConTlsHabilitadoElServicioNoArranca() {
        runner.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("SWITCH_TLS_CERT")
                    .hasMessageContaining("SWITCH_TLS_ENABLED=false");
        });
    }

    @Test
    void deshabilitarloEsExplicitoYLosClientesMandanSuNombreEnElHeader() {
        runner.withPropertyValues("switch.tls.enabled=false").run(ctx -> {
            SwitchTls tls = ctx.getBean(SwitchTls.class);
            assertThat(tls.enabled()).isFalse();
            assertThat(tls.identity()).isEqualTo("qr-service");
            assertThat(tls.materialOrNull()).isNull();
            RestClient.Builder b = RestClient.builder();
            ctx.getBean(RestClientCustomizer.class).customize(b);
            assertThat(b.build()).isNotNull();
        });
    }

    @Test
    void conMaterialCargaLaIdentidadYLaCaDeTerminalesDesdeLaVariableDocumentada() {
        TestPki.Material m = pki.service("acquirer-gateway");
        runner.withPropertyValues("switch.tls.cert=" + m.cert(), "switch.tls.key=" + m.key(), "switch.tls.ca=" + m.ca(),
                        "SWITCH_TLS_TERMINAL_CA=" + m.terminalCa(), "switch.tls.identity=acquirer-gateway")
                .run(ctx -> {
                    SwitchTls tls = ctx.getBean(SwitchTls.class);
                    assertThat(tls.enabled()).isTrue();
                    assertThat(tls.identity()).isEqualTo("acquirer-gateway");
                    // la CA de terminales se cargo: se puede armar un truststore solo de terminales
                    assertThat(tls.material().trustStore(TlsMaterial.Trust.TERMINALS).size()).isEqualTo(1);
                    RestClient.Builder b = RestClient.builder();
                    ctx.getBean(RestClientCustomizer.class).customize(b);
                    assertThat(b.build()).isNotNull();
                });
    }

    @Test
    void elHttpsDeNegocioSoloSeConfiguraSiElServicioLoActiva() {
        TestPki.Material m = pki.service("switch-router");
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SwitchTlsAutoConfiguration.class))
                .withPropertyValues("switch.tls.cert=" + m.cert(), "switch.tls.key=" + m.key(), "switch.tls.ca=" + m.ca())
                .run(ctx -> {
                    var factory = new org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory();
                    new SwitchTlsAutoConfiguration.OrderedCustomizer(ctx.getBean(SwitchTls.class),
                            ctx.getBean(SwitchTlsProperties.class)).customize(factory);
                    assertThat(factory.getSsl()).as("router: el puerto web es el de management").isNull();
                    assertThat(ctx.getBean(HttpCallers.class)).isNotNull();
                });
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SwitchTlsAutoConfiguration.class))
                .withPropertyValues("switch.tls.cert=" + m.cert(), "switch.tls.key=" + m.key(), "switch.tls.ca=" + m.ca(),
                        "switch.tls.terminal-ca=" + m.terminalCa(), "switch.tls.http.server-enabled=true",
                        "switch.tls.http.client-auth=want", "switch.tls.http.trust=services-and-terminals")
                .run(ctx -> {
                    var factory = new org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory();
                    new SwitchTlsAutoConfiguration.OrderedCustomizer(ctx.getBean(SwitchTls.class),
                            ctx.getBean(SwitchTlsProperties.class)).customize(factory);
                    assertThat(factory.getSsl().getClientAuth())
                            .isEqualTo(org.springframework.boot.web.server.Ssl.ClientAuth.WANT);
                    assertThat(factory.getSsl().getBundle()).isEqualTo(SwitchTlsAutoConfiguration.HTTP_BUNDLE);
                });
    }
}

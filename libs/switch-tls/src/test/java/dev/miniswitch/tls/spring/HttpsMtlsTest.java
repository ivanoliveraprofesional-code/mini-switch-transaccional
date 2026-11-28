package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La auto-config con Tomcat real (ADR 0018): HTTPS con certificado de cliente obligatorio, identidad del par para
 * cada endpoint, clientes que presentan su certificado y management en texto plano.
 */
class HttpsMtlsTest {

    @SpringBootApplication
    @RestController
    static class App {
        private final HttpCallers callers;

        App(HttpCallers callers) {
            this.callers = callers;
        }

        @GetMapping("/whoami")
        String whoami(HttpServletRequest request) {
            return callers.of(request).map(Object::toString).orElse("nadie");
        }
    }

    @TempDir
    static Path dir;
    static TestPki pki;
    static ConfigurableApplicationContext server;
    static int port;
    static int managementPort;

    @BeforeAll
    static void start() throws Exception {
        pki = TestPki.create(dir);
        try (ServerSocket s = new ServerSocket(0)) {
            managementPort = s.getLocalPort();
        }
        Map<String, Object> props = new HashMap<>(pki.service("token-vault").springProperties());
        props.put("switch.tls.http.server-enabled", "true");
        props.put("server.port", "0");
        props.put("management.server.port", String.valueOf(managementPort));
        props.put("management.endpoints.web.exposure.include", "health");
        props.put("spring.application.name", "token-vault");
        server = new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET).properties(props).run();
        port = ((WebServerApplicationContext) server).getWebServer().getPort();
    }

    @AfterAll
    static void stop() {
        SpringApplication.exit(server);
    }

    static RestClient clientOf(TestPki.Material who) {
        TlsMaterial m = TlsMaterial.load(who.cert(), who.key(), who.ca(), who.terminalCa());
        return RestClient.builder().baseUrl("https://localhost:" + port)
                .requestFactory(SwitchTls.enabled(m, "test").httpRequestFactory(Duration.ofSeconds(5),
                        Duration.ofSeconds(5)))
                .build();
    }

    @Test
    void elServidorVeLaIdentidadDelCertificadoDelCliente() {
        assertThat(clientOf(pki.service("acquirer-gateway")).get().uri("/whoami").retrieve().body(String.class))
                .isEqualTo("svc/acquirer-gateway");
        assertThat(clientOf(pki.service("issuer-authorizer")).get().uri("/whoami").retrieve().body(String.class))
                .isEqualTo("svc/issuer-authorizer");
    }

    @Test
    void laApiDeNegocioMandaLasCabecerasDeSeguridad() {
        var resp = clientOf(pki.service("acquirer-gateway")).get().uri("/whoami").retrieve().toEntity(String.class);
        var h = resp.getHeaders();
        assertThat(h.getFirst("Strict-Transport-Security")).startsWith("max-age=31536000");
        assertThat(h.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(h.getFirst("Content-Security-Policy")).contains("default-src 'none'");
        assertThat(h.getFirst("X-Frame-Options")).isEqualTo("DENY");
        assertThat(h.getFirst("Cache-Control")).isEqualTo("no-cache, no-store, must-revalidate");
        assertThat(h.getFirst("Cross-Origin-Resource-Policy")).isEqualTo("same-origin");
        assertThat(h.getFirst("Server")).as("sin version del servidor").isNull();
    }

    /** T9 (spec terminal comprometida): revocar sin reiniciar cierra el handshake HTTPS, tambien a quien ya entraba. */
    @Test
    void unCertificadoRevocadoDejaDeEntrarSinReiniciarElServidor() throws Exception {
        TestPki.Material qr = pki.service("qr-service");
        RestClient client = clientOf(qr);
        assertThat(client.get().uri("/whoami").retrieve().body(String.class)).isEqualTo("svc/qr-service");

        pki.revoke(qr);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        boolean rechazado = false;
        while (!rechazado && System.nanoTime() < deadline) {
            try {
                // cliente nuevo: conexion nueva, handshake nuevo contra el CRL recargado
                clientOf(qr).get().uri("/whoami").retrieve().body(String.class);
                Thread.sleep(200);
            } catch (ResourceAccessException e) {
                rechazado = true;
            }
        }
        assertThat(rechazado).as("el handshake con un certificado revocado tiene que fallar").isTrue();
        // y otro servicio sigue entrando
        assertThat(clientOf(pki.service("acquirer-gateway")).get().uri("/whoami").retrieve().body(String.class))
                .isEqualTo("svc/acquirer-gateway");
    }

    @Test
    void sinCertificadoDeClienteNoHayHandshake() {
        RestClient anonymous = RestClient.builder().baseUrl("https://localhost:" + port)
                .requestFactory(SwitchTls.insecure("test").httpRequestFactory(Duration.ofSeconds(5), null)).build();
        // Sin TLS del lado cliente: no confia en la CA (o no presenta certificado). En cualquier caso, no pasa.
        assertThatThrownBy(() -> anonymous.get().uri("/whoami").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class);
    }

    @Test
    void unaTerminalNoPasaElHandshakeDeUnServidorQueSoloConfiaEnServicios() {
        assertThatThrownBy(() -> clientOf(pki.terminal("ATM00001")).get().uri("/whoami").retrieve().body(String.class))
                .isInstanceOf(ResourceAccessException.class);
    }

    @Test
    void elTextoPlanoNoAtiendeElPuertoDeNegocio() {
        RestClient plain = RestClient.builder().baseUrl("http://localhost:" + port).build();
        assertThatThrownBy(() -> plain.get().uri("/whoami").retrieve().body(String.class)).isInstanceOf(Exception.class);
    }

    @Test
    void elPuertoDeManagementSigueEnTextoPlanoParaHealthYMetricas() {
        String health = RestClient.builder().baseUrl("http://localhost:" + managementPort).build()
                .get().uri("/actuator/health").retrieve().body(String.class);
        assertThat(health).contains("UP");
    }
}

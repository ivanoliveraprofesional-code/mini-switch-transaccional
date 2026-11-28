package dev.miniswitch.e2e;

import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Map;

/**
 * mTLS en los E2E (ADR 0018): todos los servicios hablan entre si con certificados reales de una PKI efimera, como
 * en el despliegue. Los E2E levantan los servicios sin {@code application.yml}, asi que la configuracion de TLS va
 * explicita aca.
 */
final class E2eTls {

    static final TestPki PKI;

    static {
        try {
            PKI = TestPki.create(Files.createTempDirectory("e2e-pki"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private E2eTls() {
    }

    /**
     * {@code switch.tls.*} de un servicio sin HTTPS de negocio (gateway, router, emisor), con su contrasena SCRAM de
     * prueba para Kafka (ADR 0018 etapa 3): el servicio que no usa Kafka la ignora.
     */
    static Map<String, String> service(String name) {
        Map<String, String> p = new HashMap<>(PKI.service(name).springProperties());
        p.put("switch.kafka.password", dev.miniswitch.tls.testing.TlsContainers.Kafka.password(name));
        return p;
    }

    /** {@code switch.tls.*} de un servicio con HTTPS de negocio (vault, qr-service, clearing-recon). */
    static Map<String, String> httpsService(String name, String clientAuth, String trust) {
        Map<String, String> p = service(name);
        p.put("switch.tls.http.server-enabled", "true");
        p.put("switch.tls.http.client-auth", clientAuth);
        p.put("switch.tls.http.trust", trust);
        return p;
    }

    static TlsMaterial material(TestPki.Material m) {
        return TlsMaterial.load(m.cert(), m.key(), m.ca(), m.terminalCa());
    }

    /** Contexto TLS de una terminal (su certificado + CA de servicios para verificar al gateway). */
    static SSLContext terminal(String id) {
        return material(PKI.terminal(id)).sslContext(TlsMaterial.Trust.SERVICES);
    }

    /** Cliente HTTPS que presenta el certificado de {@code who}; {@code null} = sin certificado de cliente. */
    static RestClient client(TestPki.Material who, String baseUrl) {
        SSLContext ctx;
        try {
            if (who == null) {
                ctx = SSLContext.getInstance(TlsMaterial.PROTOCOL);
                ctx.init(null, material(PKI.service("probe")).trustManagers(TlsMaterial.Trust.SERVICES), null);
            } else {
                ctx = material(who).sslContext(TlsMaterial.Trust.SERVICES);
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        HttpClient hc = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(ctx).build();
        return RestClient.builder().baseUrl(baseUrl).requestFactory(new JdkClientHttpRequestFactory(hc)).build();
    }

    /**
     * URL JDBC con TLS (verify-full) y el certificado de base de {@code service} para {@code role} contra un Postgres
     * de {@code TlsContainers.postgres}: Postgres exige certificado (CN == rol) + contrasena (ADR 0018 etapa 3).
     */
    static String jdbc(org.testcontainers.postgresql.PostgreSQLContainer pg, String service, String role) {
        return dev.miniswitch.tls.testing.TlsContainers.jdbcUrl(pg, PKI, PKI.database(service, role));
    }

    static String https(int port) {
        return "https://localhost:" + port;
    }
}

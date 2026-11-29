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
        if (!"qr-service".equals(name)) {
            p.put("spring.autoconfigure.exclude", NO_SECURITY);
        }
        return p;
    }

    /**
     * Los E2E corren todos los servicios con un solo classpath, que trae Spring Security por qr-service (ADR 0019).
     * Los demas servicios no lo tienen en produccion (su identidad es el mTLS): se excluye su autoconfiguracion.
     */
    static final String NO_SECURITY = String.join(",",
            "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration",
            "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
            "org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerAutoConfiguration",
            "org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.OAuth2ResourceServerWebSecurityAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration");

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

    // ------------------------------------------------------------------------- wallet (ADR 0019, ADR 0034)

    /** Emisor de identidad de prueba: los E2E no dependen de Keycloak (el realm se prueba aparte). */
    static final dev.miniswitch.tls.testing.WalletTokens WALLET_TOKENS = dev.miniswitch.tls.testing.WalletTokens.start();
    static final String VALKEY_PASSWORD = "valkey-qr-e2e";
    private static org.testcontainers.containers.GenericContainer<?> valkey;

    /** {@code qr.wallet.*} y Valkey con TLS (el mismo del Compose) para qr-service; Valkey se levanta una vez. */
    static synchronized Map<String, String> walletProperties() {
        if (valkey == null) {
            valkey = dev.miniswitch.tls.testing.TlsContainers.valkey(PKI, VALKEY_PASSWORD);
            valkey.start();
        }
        Map<String, String> p = new HashMap<>(WALLET_TOKENS.springProperties());
        p.putAll(dev.miniswitch.tls.testing.TlsContainers.valkeySpringProperties(valkey, VALKEY_PASSWORD));
        p.put("management.health.redis.enabled", "false");
        return p;
    }

    /** POST de la wallet como lo hace la app: token DPoP y un proof nuevo para esta URL. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> walletPost(dev.miniswitch.tls.testing.WalletTokens.Wallet w, String base, String path,
                                          Object body) {
        return client(null, base).post().uri(path).headers(h -> w.headers("POST", base + path).forEach(h::set))
                .body(body).retrieve().body(Map.class);
    }
}

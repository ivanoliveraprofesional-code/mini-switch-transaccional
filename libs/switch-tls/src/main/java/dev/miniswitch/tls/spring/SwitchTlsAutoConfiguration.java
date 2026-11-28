package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.RevocationList;
import dev.miniswitch.tls.TlsMaterial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.ssl.SslBundleRegistrar;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.boot.web.server.Ssl;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.servlet.ConfigurableServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * mTLS para los servicios Spring (ADR 0018): carga el material, configura el HTTPS de negocio (si el servicio lo
 * activa) y hace que todo {@link RestClient.Builder} del contexto presente el certificado del servicio.
 */
@AutoConfiguration
@EnableConfigurationProperties(SwitchTlsProperties.class)
public class SwitchTlsAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SwitchTlsAutoConfiguration.class);
    static final String HTTP_BUNDLE = "switch-http";
    /** Bundle de cliente (certificado propio + CA de servicios): lo usa Kafka ({@link KafkaTlsDefaults}). */
    static final String CLIENT_BUNDLE = "switch-client";

    @Bean
    SslBundleRegistrar switchClientBundle(SwitchTls tls) {
        return registry -> {
            if (tls.enabled()) {
                TlsMaterial m = tls.material();
                registry.registerBundle(CLIENT_BUNDLE, SslBundle.of(
                        SslStoreBundle.of(m.keyStore(), m.keyStorePassword(),
                                m.trustStore(TlsMaterial.Trust.SERVICES)),
                        SslBundleKey.of(m.keyStorePassword(), "switch"),
                        SslOptions.of(null, new String[] {TlsMaterial.PROTOCOL})));
            }
        };
    }

    @Bean
    SwitchTls switchTls(SwitchTlsProperties p, Environment env) {
        String identity = p.identity() != null ? p.identity() : env.getProperty("spring.application.name", "unknown");
        if (!p.enabled()) {
            log.warn("INSEGURO: mTLS deshabilitado (switch.tls.enabled=false). La identidad viaja en un header y "
                    + "cualquiera en la red puede falsificarla. Solo para desarrollo y tests (ADR 0018).");
            return SwitchTls.insecure(identity);
        }
        if (p.cert() == null || p.key() == null || p.ca() == null) {
            throw new IllegalStateException("mTLS habilitado y falta material: configurar SWITCH_TLS_CERT, "
                    + "SWITCH_TLS_KEY y SWITCH_TLS_CA (o SWITCH_TLS_ENABLED=false solo en desarrollo)");
        }
        // SWITCH_TLS_TERMINAL_CA no se liga solo a "terminal-ca" (Spring lo leeria como terminal.ca): se lee explicito.
        java.nio.file.Path terminalCa = p.terminalCa();
        String fromEnv = env.getProperty("SWITCH_TLS_TERMINAL_CA");
        if (terminalCa == null && fromEnv != null && !fromEnv.isBlank()) {
            terminalCa = java.nio.file.Path.of(fromEnv);
        }
        TlsMaterial material = TlsMaterial.load(p.cert(), p.key(), p.ca(), terminalCa);
        if (p.crl() != null) {
            // Falla cerrada: si el CRL no se puede leer o no verifica, load() tira y el servicio no arranca.
            RevocationList crl = RevocationList.load(p.crl(), material.authorities(), java.time.Clock.systemUTC());
            material.withRevocation(crl);
            crl.startReloading(p.crlReload());
            log.info("CRL cargado: {} certificados revocados, recarga cada {}", crl.revokedCount(), p.crlReload());
        } else {
            log.warn("sin CRL (SWITCH_TLS_CRL): un certificado comprometido sigue valido hasta vencer (ADR 0018)");
        }
        log.info("mTLS habilitado: identidad svc/{}, TLS {}", identity, TlsMaterial.PROTOCOL);
        return SwitchTls.enabled(material, identity);
    }

    /** Falla cerrada de Kafka (ADR 0018 etapa 3): un servicio con Kafka y TLS no arranca sin su contrasena SCRAM. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.kafka.core.KafkaTemplate")
    static class KafkaScram {

        @Bean
        Object switchKafkaScramCheck(Environment env) {
            KafkaTlsDefaults.verify(env);
            return new Object();
        }
    }

    /** Estado del CRL para alertas: vencido, revocados y recargas fallidas. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class CrlMetrics {

        @Bean
        io.micrometer.core.instrument.binder.MeterBinder switchTlsCrlMetrics(SwitchTls tls) {
            return registry -> {
                if (!tls.enabled()) {
                    return;
                }
                tls.material().revocation().ifPresent(crl -> {
                    io.micrometer.core.instrument.Gauge.builder("switch_tls_crl_stale", crl, c -> c.stale() ? 1 : 0)
                            .description("1 si el CRL vencio (nextUpdate en el pasado)").register(registry);
                    io.micrometer.core.instrument.Gauge.builder("switch_tls_crl_revoked", crl, RevocationList::revokedCount)
                            .description("certificados revocados en el CRL vigente").register(registry);
                    io.micrometer.core.instrument.Gauge.builder("switch_tls_crl_reload_failures", crl,
                            RevocationList::failedReloads).description("recargas del CRL fallidas seguidas")
                            .register(registry);
                });
            };
        }
    }

    /**
     * CRL tambien en el handshake HTTPS: Tomcat arma sus trust managers desde el keystore del bundle, no con los de
     * {@link TlsMaterial}, asi que se le da el archivo de CRL y se recargan sus contextos TLS cuando cambia. El chequeo
     * por request ({@link HttpCallers}) queda como segunda barrera.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.tomcat.TomcatConnectorCustomizer")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class TomcatCrl {

        @Bean
        org.springframework.boot.tomcat.TomcatConnectorCustomizer switchTlsTomcatCrl(SwitchTls tls, SwitchTlsProperties p) {
            return connector -> {
                if (!tls.enabled() || !p.http().serverEnabled() || p.crl() == null) {
                    return;
                }
                for (org.apache.tomcat.util.net.SSLHostConfig host : connector.findSslHostConfigs()) {
                    host.setCertificateRevocationListFile(p.crl().toAbsolutePath().toString());
                }
                tls.material().revocation().ifPresent(crl -> crl.onChange(c -> {
                    if (connector.getProtocolHandler() instanceof org.apache.coyote.http11.AbstractHttp11Protocol<?> h) {
                        h.reloadSslHostConfigs();
                    }
                }));
            };
        }
    }

    /** Solo si el servicio usa RestClient (modulo spring-boot-restclient en Boot 4). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.restclient.RestClientCustomizer")
    static class Rest {

        @Bean
        RestClientCustomizer switchTlsRestClient(SwitchTls tls) {
            return builder -> {
                if (!tls.enabled()) {
                    builder.defaultHeader(HttpCallers.INSECURE_HEADER, tls.identity());
                    return;
                }
                builder.requestFactory(tls.httpRequestFactory(Duration.ofSeconds(5), null));
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Servlet {

        @Bean
        HttpCallers httpCallers(SwitchTls tls) {
            return new HttpCallers(tls);
        }

        /** Cabeceras de seguridad en la API de negocio (no en el puerto de management, que es otro contexto). */
        @Bean
        org.springframework.boot.web.servlet.FilterRegistrationBean<SecurityHeadersFilter> securityHeaders() {
            var r = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new SecurityHeadersFilter());
            r.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
            return r;
        }

        @Bean
        SslBundleRegistrar switchHttpBundle(SwitchTls tls, SwitchTlsProperties p) {
            return registry -> {
                if (tls.enabled() && p.http().serverEnabled()) {
                    TlsMaterial m = tls.material();
                    registry.registerBundle(HTTP_BUNDLE, SslBundle.of(
                            SslStoreBundle.of(m.keyStore(), m.keyStorePassword(),
                                    m.trustStore(p.http().trust())),
                            SslBundleKey.of(m.keyStorePassword(), "switch"),
                            SslOptions.of(null, new String[] {TlsMaterial.PROTOCOL})));
                }
            };
        }

        /** Despues del customizer de Spring Boot (que copia {@code server.ssl}), para que no lo pise. */
        @Bean
        WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> switchTlsServer(SwitchTls tls,
                                                                                         SwitchTlsProperties p) {
            return new OrderedCustomizer(tls, p);
        }
    }

    static final class OrderedCustomizer
            implements WebServerFactoryCustomizer<ConfigurableServletWebServerFactory>, Ordered {

        private final SwitchTls tls;
        private final SwitchTlsProperties p;

        OrderedCustomizer(SwitchTls tls, SwitchTlsProperties p) {
            this.tls = tls;
            this.p = p;
        }

        @Override
        public void customize(ConfigurableServletWebServerFactory factory) {
            if (!tls.enabled() || !p.http().serverEnabled()) {
                return;
            }
            Ssl ssl = new Ssl();
            ssl.setEnabled(true);
            ssl.setBundle(HTTP_BUNDLE);
            ssl.setClientAuth(p.http().clientAuth() == SwitchTlsProperties.ClientAuth.NEED
                    ? Ssl.ClientAuth.NEED : Ssl.ClientAuth.WANT);
            factory.setSsl(ssl);
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }
}

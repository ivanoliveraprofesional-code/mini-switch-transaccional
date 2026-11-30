package dev.miniswitch.tls.spring;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Kafka con certificado + SCRAM por defecto (ADR 0018, etapas 2 y 3). */
class KafkaTlsDefaultsTest {

    static StandardEnvironment env(Map<String, Object> app) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("app", app));
        new KafkaTlsDefaults().postProcessEnvironment(env, new SpringApplication());
        return env;
    }

    @Test
    void conContrasenaKafkaVaPorTlsConElBundleYScramConLaIdentidadDelServicio() {
        StandardEnvironment env = env(Map.of("spring.application.name", "acquirer-gateway",
                "spring.kafka.bootstrap-servers", "kafka:9092", "switch.kafka.password", "s3cr3t"));
        assertThat(env.getProperty("spring.kafka.security.protocol")).isEqualTo("SASL_SSL");
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isEqualTo(SwitchTlsAutoConfiguration.CLIENT_BUNDLE);
        assertThat(env.getProperty("spring.kafka.properties.sasl.mechanism")).isEqualTo("SCRAM-SHA-512");
        assertThat(env.getProperty("spring.kafka.properties.sasl.jaas.config"))
                .contains("ScramLoginModule required", "username=\"acquirer-gateway\"", "password=\"s3cr3t\"");
        // Con la menor precedencia: ultima fuente, y el post-procesador corre despues de los de Spring.
        assertThat(env.getPropertySources().stream().reduce((a, b) -> b).orElseThrow().getName())
                .isEqualTo(KafkaTlsDefaults.SOURCE);
        assertThat(new KafkaTlsDefaults().getOrder()).isEqualTo(Ordered.LOWEST_PRECEDENCE);
    }

    /** M6b: MSK autentica por certificado; sin SASL ni contrasena. */
    @Test
    void conMtlsSoloVaElCertificadoSinScramNiContrasena() {
        StandardEnvironment env = env(Map.of("spring.application.name", "qr-service", "switch.kafka.auth", "mtls"));
        assertThat(env.getProperty("spring.kafka.security.protocol")).isEqualTo("SSL");
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isEqualTo(SwitchTlsAutoConfiguration.CLIENT_BUNDLE);
        assertThat(env.getProperty("spring.kafka.properties.sasl.mechanism")).isNull();
        assertThat(env.getProperty("spring.kafka.properties.sasl.jaas.config")).isNull();
        KafkaTlsDefaults.verify(env);   // sin contrasena: no falla
        assertThatThrownBy(() -> env(Map.of("switch.kafka.auth", "plaintext")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("scram o mtls");
    }

    @Test
    void laIdentidadExplicitaGanaAlNombreDeLaAplicacion() {
        StandardEnvironment env = env(Map.of("spring.application.name", "x", "switch.tls.identity", "switch-router",
                "switch.kafka.password", "p"));
        assertThat(env.getProperty("spring.kafka.properties.sasl.jaas.config")).contains("username=\"switch-router\"");
    }

    @Test
    void loQueElServicioConfiguraExplicitamenteGana() {
        StandardEnvironment env = env(Map.of("spring.kafka.ssl.bundle", "otro", "switch.kafka.password", "p",
                "spring.application.name", "qr-service"));
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isEqualTo("otro");
        assertThat(env.getProperty("spring.kafka.security.protocol")).isEqualTo("SASL_SSL");
    }

    @Test
    void fallaCerradaSiElServicioUsaKafkaYFaltaLaContrasena() {
        assertThatThrownBy(() -> KafkaTlsDefaults.verify(env(Map.of("spring.application.name", "switch-router"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SWITCH_KAFKA_PASSWORD");
        KafkaTlsDefaults.verify(env(Map.of("spring.application.name", "switch-router", "switch.kafka.password", "p")));
        // sin TLS no se exige (modo inseguro de desarrollo)
        KafkaTlsDefaults.verify(env(Map.of("switch.tls.enabled", "false")));
        // un JAAS propio explicito tampoco
        KafkaTlsDefaults.verify(env(Map.of("spring.kafka.properties.sasl.jaas.config", "otro;")));
    }

    @Test
    void laContrasenaQueLlegaDespuesTambienSeUsa() {
        // como @DynamicPropertySource en un test: la propiedad aparece despues del post-procesador
        StandardEnvironment env = env(Map.of("spring.application.name", "qr-service"));
        env.getPropertySources().addFirst(new MapPropertySource("tarde", Map.of("switch.kafka.password", "tarde")));
        assertThat(env.getProperty("spring.kafka.properties.sasl.jaas.config")).contains("password=\"tarde\"");
    }

    @Test
    void unaContrasenaOIdentidadQueRomperiaLaConfiguracionJaasSeRechazaSinMostrarla() {
        assertThatThrownBy(() -> KafkaTlsDefaults.verify(env(Map.of("spring.application.name", "gw",
                "switch.kafka.password", "a\"b")))).isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("a\"b");
        assertThatThrownBy(() -> KafkaTlsDefaults.verify(env(Map.of("spring.application.name", "gw x",
                "switch.kafka.password", "p")))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void enElModoInseguroDeDesarrolloNoSeAgregaTls() {
        StandardEnvironment env = env(Map.of("switch.tls.enabled", "false", "spring.kafka.bootstrap-servers", "k:9092"));
        assertThat(env.getProperty("spring.kafka.security.protocol")).isNull();
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isNull();
        assertThat(env.getPropertySources().contains(KafkaTlsDefaults.SOURCE)).isFalse();
    }
}

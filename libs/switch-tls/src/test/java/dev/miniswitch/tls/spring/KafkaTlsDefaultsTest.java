package dev.miniswitch.tls.spring;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kafka por TLS por defecto (ADR 0018, segunda etapa): sin configurar nada, cada servicio habla SSL con su certificado. */
class KafkaTlsDefaultsTest {

    static StandardEnvironment env(Map<String, Object> app) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("app", app));
        new KafkaTlsDefaults().postProcessEnvironment(env, new SpringApplication());
        return env;
    }

    @Test
    void sinConfigurarNadaKafkaVaPorTlsConElBundleDelServicio() {
        StandardEnvironment env = env(Map.of());
        assertThat(env.getProperty("spring.kafka.security.protocol")).isEqualTo("SSL");
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isEqualTo(SwitchTlsAutoConfiguration.CLIENT_BUNDLE);
        // Con la menor precedencia: ultima fuente, y el post-procesador corre despues de los de Spring.
        assertThat(env.getPropertySources().stream().reduce((a, b) -> b).orElseThrow().getName())
                .isEqualTo(KafkaTlsDefaults.SOURCE);
        assertThat(new KafkaTlsDefaults().getOrder()).isEqualTo(Ordered.LOWEST_PRECEDENCE);
    }

    @Test
    void loQueElServicioConfiguraExplicitamenteGana() {
        StandardEnvironment env = env(Map.of("spring.kafka.ssl.bundle", "otro"));
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isEqualTo("otro");
        assertThat(env.getProperty("spring.kafka.security.protocol")).isEqualTo("SSL");
    }

    @Test
    void enElModoInseguroDeDesarrolloNoSeAgregaTls() {
        StandardEnvironment env = env(Map.of("switch.tls.enabled", "false"));
        assertThat(env.getProperty("spring.kafka.security.protocol")).isNull();
        assertThat(env.getProperty("spring.kafka.ssl.bundle")).isNull();
        assertThat(env.getPropertySources().contains(KafkaTlsDefaults.SOURCE)).isFalse();
    }
}

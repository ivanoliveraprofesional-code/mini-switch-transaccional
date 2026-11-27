package dev.miniswitch.tls.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Kafka por TLS con el certificado del servicio (ADR 0018, segunda etapa). Con {@code switch.tls.enabled} (por
 * defecto {@code true}) agrega, con la menor precedencia, {@code spring.kafka.security.protocol=SSL} y
 * {@code spring.kafka.ssl.bundle=switch-client}: el productor, el consumidor y el admin de Spring presentan el
 * certificado del servicio y verifican el del broker. Lo que el servicio configure explicitamente gana.
 */
public final class KafkaTlsDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE = "switchTlsKafkaDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        if (!env.getProperty("switch.tls.enabled", Boolean.class, true)) {
            return;
        }
        env.getPropertySources().addLast(new MapPropertySource(SOURCE, Map.of(
                "spring.kafka.security.protocol", "SSL",
                "spring.kafka.ssl.bundle", SwitchTlsAutoConfiguration.CLIENT_BUNDLE)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

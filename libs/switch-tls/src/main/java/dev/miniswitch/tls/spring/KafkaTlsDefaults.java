package dev.miniswitch.tls.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Kafka con dos factores (ADR 0018, etapas 2 y 3). Con {@code switch.tls.enabled} (por defecto {@code true}) agrega,
 * con la menor precedencia:
 * <ul>
 *   <li>{@code spring.kafka.security.protocol=SASL_SSL} y {@code spring.kafka.ssl.bundle=switch-client}: el certificado
 *   del servicio y la verificacion del broker;</li>
 *   <li>SCRAM-SHA-512 con el usuario = identidad del servicio y la contrasena {@code switch.kafka.password}
 *   ({@code SWITCH_KAFKA_PASSWORD}). El broker exige que el usuario SCRAM sea el mismo servicio que el certificado.</li>
 * </ul>
 * Lo que el servicio configure explicitamente gana. Falla cerrada: si el servicio usa Kafka
 * ({@code spring.kafka.bootstrap-servers}) y falta la contrasena, no arranca.
 */
public final class KafkaTlsDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE = "switchTlsKafkaDefaults";
    static final String PASSWORD = "switch.kafka.password";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        if (!env.getProperty("switch.tls.enabled", Boolean.class, true)) {
            return;
        }
        Map<String, Object> defaults = new java.util.HashMap<>(Map.of(
                "spring.kafka.security.protocol", "SASL_SSL",
                "spring.kafka.ssl.bundle", SwitchTlsAutoConfiguration.CLIENT_BUNDLE,
                "spring.kafka.properties.sasl.mechanism", "SCRAM-SHA-512"));
        String password = env.getProperty(PASSWORD);
        boolean usesKafka = env.containsProperty("spring.kafka.bootstrap-servers");
        if (password == null || password.isBlank()) {
            if (usesKafka && !env.containsProperty("spring.kafka.properties.sasl.jaas.config")) {
                throw new IllegalStateException("Kafka con TLS exige la contrasena SCRAM del servicio: configurar "
                        + "SWITCH_KAFKA_PASSWORD (o SWITCH_TLS_ENABLED=false solo en desarrollo)");
            }
        } else {
            String user = env.getProperty("switch.tls.identity", env.getProperty("spring.application.name", ""));
            if (user.isBlank() || !user.matches("[A-Za-z0-9][A-Za-z0-9-]{0,62}") || password.contains("\"")) {
                throw new IllegalStateException("identidad o contrasena SCRAM invalidas para Kafka");
            }
            defaults.put("spring.kafka.properties.sasl.jaas.config",
                    "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"" + user
                            + "\" password=\"" + password + "\";");
        }
        env.getPropertySources().addLast(new MapPropertySource(SOURCE, defaults));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

package dev.miniswitch.tls.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Kafka con dos factores (ADR 0018, etapas 2 y 3). Con {@code switch.tls.enabled} (por defecto {@code true}) agrega,
 * con la menor precedencia:
 * <ul>
 *   <li>{@code spring.kafka.security.protocol=SASL_SSL} y {@code spring.kafka.ssl.bundle=switch-client}: el certificado
 *   del servicio y la verificacion del broker;</li>
 *   <li>SCRAM-SHA-512 con el usuario = identidad del servicio y la contrasena {@code switch.kafka.password}
 *   ({@code SWITCH_KAFKA_PASSWORD}). El broker exige que el usuario SCRAM sea el mismo servicio que el certificado.</li>
 * </ul>
 * Con {@code switch.kafka.auth=mtls} (MSK en AWS, M6b): solo el certificado ({@code SSL}, sin SASL). MSK autentica por
 * TLS de cliente <b>o</b> por SCRAM en listeners distintos, no por los dos en la misma conexion; en AWS se queda el
 * certificado (la identidad es el certificado, ADR 0018) y las ACL van por su DN. El default sigue siendo {@code scram}.
 * La configuracion JAAS lleva <i>placeholders</i>: se resuelven al configurar Kafka, con el entorno completo (tambien
 * propiedades que llegan despues, como las de un test). Lo que el servicio configure explicitamente gana. Falla
 * cerrada: {@link #verify} (lo llama la auto-config si el servicio usa Kafka) no deja arrancar sin contrasena valida.
 */
public final class KafkaTlsDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE = "switchTlsKafkaDefaults";
    static final String PASSWORD = "switch.kafka.password";
    static final String AUTH = "switch.kafka.auth";
    private static final Pattern IDENTITY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,62}");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        if (!env.getProperty("switch.tls.enabled", Boolean.class, true)) {
            return;
        }
        if (mtlsOnly(env)) {
            env.getPropertySources().addLast(new MapPropertySource(SOURCE, Map.of(
                    "spring.kafka.security.protocol", "SSL",
                    "spring.kafka.ssl.bundle", SwitchTlsAutoConfiguration.CLIENT_BUNDLE)));
            return;
        }
        env.getPropertySources().addLast(new MapPropertySource(SOURCE, Map.of(
                "spring.kafka.security.protocol", "SASL_SSL",
                "spring.kafka.ssl.bundle", SwitchTlsAutoConfiguration.CLIENT_BUNDLE,
                "spring.kafka.properties.sasl.mechanism", "SCRAM-SHA-512",
                "spring.kafka.properties.sasl.jaas.config",
                "org.apache.kafka.common.security.scram.ScramLoginModule required "
                        + "username=\"${switch.tls.identity:${spring.application.name}}\" "
                        + "password=\"${" + PASSWORD + "}\";")));
    }

    /**
     * Falla cerrada para un servicio que usa Kafka con TLS: tiene que haber contrasena SCRAM y una identidad valida (y
     * nada que rompa la configuracion JAAS). Los mensajes nunca incluyen la contrasena.
     */
    static void verify(Environment env) {
        if (!env.getProperty("switch.tls.enabled", Boolean.class, true) || mtlsOnly(env)) {
            return;
        }
        String password = env.getProperty(PASSWORD);
        if (password == null || password.isBlank()) {
            if (explicitJaas(env)) {
                return; // el servicio configuro su propio JAAS explicitamente
            }
            throw new IllegalStateException("Kafka con TLS exige la contrasena SCRAM del servicio: configurar "
                    + "SWITCH_KAFKA_PASSWORD (o SWITCH_TLS_ENABLED=false solo en desarrollo)");
        }
        String user = env.getProperty("switch.tls.identity", env.getProperty("spring.application.name", ""));
        if (!IDENTITY.matcher(user).matches() || password.contains("\"") || password.contains("\\")) {
            throw new IllegalStateException("identidad o contrasena SCRAM invalidas para Kafka");
        }
    }

    /** {@code scram} (default) o {@code mtls}; otro valor no arranca (no se adivina un modo de autenticacion). */
    static boolean mtlsOnly(Environment env) {
        String auth = env.getProperty(AUTH, "scram");
        return switch (auth) {
            case "scram" -> false;
            case "mtls" -> true;
            default -> throw new IllegalStateException("switch.kafka.auth invalido (scram o mtls)");
        };
    }

    /** Alguna fuente que no es la nuestra define el JAAS (sin resolverlo: el nuestro tiene placeholders). */
    private static boolean explicitJaas(Environment env) {
        if (!(env instanceof ConfigurableEnvironment ce)) {
            return false;
        }
        for (var ps : ce.getPropertySources()) {
            if (!SOURCE.equals(ps.getName()) && ps.containsProperty("spring.kafka.properties.sasl.jaas.config")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

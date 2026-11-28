package dev.miniswitch.observability;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Defaults de telemetria comunes a todos los servicios. Se agregan con la <b>menor</b> precedencia: cualquier
 * {@code application.yml}, variable de entorno o argumento los pisa.
 *
 * <ul>
 *   <li><b>Puerto de gestion 8081</b> separado del trafico de negocio: health, info y prometheus nunca se exponen
 *       en el puerto publico. Solo esos tres endpoints; health sin detalles.</li>
 *   <li><b>Probes</b> liveness/readiness para el orquestador y el HEALTHCHECK de la imagen.</li>
 *   <li><b>Trazas</b> W3C (traceparent) exportadas por OTLP/HTTP a {@code OTEL_EXPORTER_OTLP_ENDPOINT}. El export
 *       solo se habilita si esa variable esta definida (en tests y local no hay colector).</li>
 *   <li><b>Baggage {@code rrn}</b>: el gateway lo setea una vez; viaja en headers por Kafka, gRPC y HTTP y cada servicio
 *       lo tiene en el MDC, asi que aparece en todas las lineas JSON de la transaccion.</li>
 *   <li><b>Metricas</b> con histogramas para los timers del switch (percentiles en el dashboard) y tags comunes.</li>
 *   <li>Observacion de Kafka (template y listeners) para propagar el contexto de traza.</li>
 *   <li>Apagado ordenado (graceful) para no cortar autorizaciones en vuelo.</li>
 * </ul>
 */
public class ObservabilityDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "miniSwitchObservabilityDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("management.server.port", "${MANAGEMENT_PORT:8081}");
        d.put("management.endpoints.web.exposure.include", "health,info,prometheus,openapi");
        d.put("management.endpoint.health.probes.enabled", "true");
        d.put("management.endpoint.health.show-details", "never");
        d.put("management.endpoint.health.show-components", "never");
        d.put("management.info.env.enabled", "false");

        d.put("management.tracing.sampling.probability", "${TRACING_SAMPLING_PROBABILITY:1.0}");
        d.put("management.tracing.propagation.type", "w3c");
        d.put("management.tracing.baggage.remote-fields", "rrn");
        d.put("management.tracing.baggage.correlation.fields", "rrn");
        d.put("management.tracing.baggage.tag-fields", "rrn");
        d.put("management.opentelemetry.tracing.export.otlp.endpoint", "${OTEL_EXPORTER_OTLP_ENDPOINT:http://localhost:4318}/v1/traces");
        String otlp = env.getProperty("OTEL_EXPORTER_OTLP_ENDPOINT");
        d.put("management.tracing.export.otlp.enabled", String.valueOf(otlp != null && !otlp.isBlank()));
        d.put("management.opentelemetry.resource-attributes.service.version", "${SERVICE_VERSION:dev}");
        d.put("management.opentelemetry.resource-attributes.deployment.environment", "${DEPLOY_ENV:local}");

        d.put("management.metrics.tags.application", "${spring.application.name:unknown}");
        d.put("management.metrics.tags.environment", "${DEPLOY_ENV:local}");
        d.put("management.metrics.distribution.percentiles-histogram.switch", "true");
        d.put("management.metrics.distribution.percentiles-histogram.http.server.requests", "true");
        d.put("management.metrics.distribution.percentiles-histogram.http.client.requests", "true");
        d.put("management.metrics.distribution.percentiles-histogram.grpc", "true");
        d.put("management.metrics.distribution.slo.switch", "50ms,100ms,300ms,1s,5s");

        d.put("spring.kafka.template.observation-enabled", "true");
        d.put("spring.kafka.listener.observation-enabled", "true");

        d.put("spring.main.banner-mode", "off"); // stdout = solo JSON
        d.put("server.shutdown", "graceful");
        d.put("spring.lifecycle.timeout-per-shutdown-phase", "20s");
        d.put("server.server-header", "");
        d.put("server.error.include-message", "never");
        d.put("server.error.include-stacktrace", "never");
        d.put("server.error.whitelabel.enabled", "false");
        env.getPropertySources().addLast(new MapPropertySource(SOURCE_NAME, d));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

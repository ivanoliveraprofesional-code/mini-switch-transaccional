package dev.miniswitch.observability;

import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/** Expone {@link SwitchTelemetry} con el registry de observaciones y el tracer de Spring Boot. */
@AutoConfiguration(afterName = {
        "org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration"})
public class SwitchObservabilityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    SwitchTelemetry switchTelemetry(ObjectProvider<ObservationRegistry> registry, ObjectProvider<Tracer> tracer) {
        return new SwitchTelemetry(registry.getIfAvailable(() -> ObservationRegistry.NOOP),
                tracer.getIfAvailable(() -> Tracer.NOOP));
    }

    /**
     * Sin trazas ni metricas HTTP de /actuator: health checks cada 15 s y el scrape de Prometheus taparian las trazas de
     * las transacciones en Tempo y gastarian presupuesto de muestreo.
     */
    @Bean
    ObservationPredicate switchIgnoreActuatorObservations() {
        return (name, context) -> !isActuatorRequest(context);
    }

    static boolean isActuatorRequest(Object context) {
        if (!(context instanceof ServerRequestObservationContext server)) {
            return false;
        }
        var request = server.getCarrier();
        String uri = request == null ? null : request.getRequestURI();
        return uri != null && uri.startsWith("/actuator");
    }
}

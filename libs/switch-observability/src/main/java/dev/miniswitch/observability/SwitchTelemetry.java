package dev.miniswitch.observability;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Tracer;

import java.util.function.Supplier;

/**
 * Helper para instrumentar una unidad de trabajo del switch (un mensaje, una autorizacion, un ruteo) con una
 * sola llamada: crea la Observation (span + timer {@code switch.<nombre>} con histograma) y, si se pasa el RRN,
 * lo pone como baggage para que viaje a los servicios siguientes y aparezca en sus logs.
 *
 * <p>Convencion de tags (baja cardinalidad, van a las metricas): {@code mti}, {@code response_code},
 * {@code outcome} (approved / declined / error), {@code issuer}, {@code transaction_type}.
 * Alta cardinalidad (solo trazas, nunca metricas): {@code rrn}, {@code terminal_id}, {@code stan}.
 * Nunca PAN ni token.
 */
public final class SwitchTelemetry {

    private final ObservationRegistry registry;
    private final Tracer tracer;

    public SwitchTelemetry(ObservationRegistry registry, Tracer tracer) {
        this.registry = registry == null ? ObservationRegistry.NOOP : registry;
        this.tracer = tracer == null ? Tracer.NOOP : tracer;
    }

    public static SwitchTelemetry noop() {
        return new SwitchTelemetry(ObservationRegistry.NOOP, Tracer.NOOP);
    }

    /** Unidad de trabajo en curso. Los tags de resultado se agregan antes de {@link #close()}. */
    public final class Unit implements AutoCloseable {
        private final Observation observation;
        private final Observation.Scope scope;
        private final BaggageInScope baggage;

        private Unit(Observation observation, String rrn) {
            this.observation = observation.start();
            this.scope = this.observation.openScope();
            this.baggage = rrn == null || rrn.isBlank() ? null : tracer.createBaggageInScope("rrn", rrn);
        }

        public Unit low(String key, String value) {
            observation.lowCardinalityKeyValue(KeyValue.of(key, value == null ? "none" : value));
            return this;
        }

        public Unit high(String key, String value) {
            if (value != null) {
                observation.highCardinalityKeyValue(KeyValue.of(key, value));
            }
            return this;
        }

        public Unit error(Throwable t) {
            observation.error(t);
            return this;
        }

        /** Marca el resultado ISO: response_code y outcome (approved si 00). */
        public Unit outcome(String responseCode) {
            low("response_code", responseCode);
            low("outcome", "00".equals(responseCode) ? "approved" : "declined");
            return this;
        }

        @Override
        public void close() {
            if (baggage != null) {
                baggage.close();
            }
            scope.close();
            observation.stop();
        }
    }

    /**
     * Abre una unidad de trabajo. {@code name} sin prefijo: "gateway.message" genera el timer
     * {@code switch.gateway.message} y el span con ese nombre.
     */
    public Unit start(String name, String rrn) {
        Observation o = Observation.createNotStarted("switch." + name, registry)
                .lowCardinalityKeyValue("outcome", "error")
                .lowCardinalityKeyValue("response_code", "none");
        return new Unit(o, rrn);
    }

    /** Variante funcional para trabajo que devuelve un valor sin tags de resultado. */
    public <T> T observe(String name, Supplier<T> work) {
        try (Unit u = start(name, null)) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                u.error(e);
                throw e;
            }
        }
    }
}

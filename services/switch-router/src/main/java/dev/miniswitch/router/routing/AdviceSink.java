package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;

/** Almacenamiento durable de advices 0120 de STIP (Kafka {@code auth.advices}). */
public interface AdviceSink {

    /** Mensaje del advice: los datos del 0200 aprobado en STIP y el codigo de autorizacion entregado. */
    record Advice(AuthorizationRequest original, String authorizationId) {
    }

    /**
     * Guarda el advice de forma durable. {@code false} si no se pudo: en ese caso el router NO aprueba en STIP.
     */
    boolean store(Advice advice);

    AdviceSink NONE = advice -> false;
}

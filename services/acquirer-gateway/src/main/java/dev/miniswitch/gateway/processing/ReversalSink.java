package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.auth.AuthorizationRequest;

/**
 * Entrada al store-and-forward de reversos (ADR 0007, spec M2). El gateway es el unico que origina reversos.
 */
public interface ReversalSink {

    /** Por que se origina el reverso (para metricas y logs). */
    enum Origin {
        /** El gateway no recibio respuesta del router a tiempo. */
        ROUTER_TIMEOUT,
        /** El router respondio 91: el emisor pudo haber aplicado el efecto. */
        ISSUER_UNAVAILABLE,
        /** La terminal envio un 0420/0421 (timeout de la terminal o no dispenso). */
        TERMINAL
    }

    /**
     * Encola el reverso para enviarlo hasta que el emisor acuse. Devuelve {@code false} si no se pudo aceptar
     * (buffer lleno): en ese caso la terminal tiene que reintentar con su propio SAF.
     */
    boolean submit(AuthorizationRequest reversal, Origin origin);
}

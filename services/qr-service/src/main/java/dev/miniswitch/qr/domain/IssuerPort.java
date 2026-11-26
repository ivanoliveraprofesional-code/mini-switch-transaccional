package dev.miniswitch.qr.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;

/** El emisor visto desde qr-service (gRPC con deadline en el adaptador). */
public interface IssuerPort {

    sealed interface Outcome permits Answered, Rejected, Unknown {
    }

    /** El emisor respondio (aprobado o no). */
    record Answered(AuthorizationResponse response) implements Outcome {
    }

    /** El emisor rechazo el pedido por invalido: seguro que no hubo efecto. */
    record Rejected(String reason) implements Outcome {
    }

    /** Sin respuesta (timeout, no disponible): el efecto es incierto. */
    record Unknown(String reason) implements Outcome {
    }

    Outcome authorize(AuthorizationRequest request);

    Outcome reverse(AuthorizationRequest reversal);

    Outcome credit(AuthorizationRequest credit);
}

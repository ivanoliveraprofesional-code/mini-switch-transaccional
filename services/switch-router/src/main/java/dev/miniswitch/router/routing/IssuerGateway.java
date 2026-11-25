package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;

import java.time.Duration;

/** Puerto hacia los emisores (gRPC en produccion). */
public interface IssuerGateway {

    AuthorizationResponse authorize(String issuerId, AuthorizationRequest request, Duration deadline)
            throws IssuerUnavailableException, IssuerRejectedRequestException;

    /** Reverso 0420 (spec M2). Idempotente en el emisor: reintentar es seguro. */
    AuthorizationResponse reverse(String issuerId, AuthorizationRequest reversal, Duration deadline)
            throws IssuerUnavailableException, IssuerRejectedRequestException;

    /** Advice 0120 de una aprobacion de STIP. Idempotente en el emisor. */
    AuthorizationResponse advise(String issuerId, AuthorizationRequest original, String standInAuthorizationId,
                                 Duration deadline) throws IssuerUnavailableException, IssuerRejectedRequestException;

    /** El emisor no respondio a tiempo o no esta disponible: candidato a STIP (M2). */
    final class IssuerUnavailableException extends Exception {
        public IssuerUnavailableException(String message) {
            super(message);
        }
    }

    /** El emisor rechazo el formato de la solicitud. */
    final class IssuerRejectedRequestException extends Exception {
        public IssuerRejectedRequestException(String message) {
            super(message);
        }
    }
}

package dev.miniswitch.common.auth;

import dev.miniswitch.common.iso.ResponseCode;

import java.util.Objects;

/**
 * Respuesta canonica interna.
 *
 * @param responseCode     campo 39
 * @param authorizationId  campo 38 (solo si aprobada)
 * @param rrn              campo 37 (eco)
 * @param stan             campo 11 (eco)
 * @param availableBalance saldo disponible en unidades menores despues de la operacion (null si no aplica)
 * @param stoodIn          true si respondio el STIP del router en lugar del emisor
 */
public record AuthorizationResponse(
        ResponseCode responseCode,
        String authorizationId,
        String rrn,
        String stan,
        Long availableBalance,
        boolean stoodIn) {

    public AuthorizationResponse {
        Objects.requireNonNull(responseCode, "responseCode");
        if (responseCode.isApproved() && (authorizationId == null || authorizationId.isBlank())) {
            throw new IllegalArgumentException("una aprobacion requiere codigo de autorizacion");
        }
    }

    public static AuthorizationResponse declined(ResponseCode code, AuthorizationRequest req) {
        return new AuthorizationResponse(code, null, req.rrn(), req.stan(), null, false);
    }

    public static AuthorizationResponse declined(ResponseCode code, String rrn, String stan) {
        return new AuthorizationResponse(code, null, rrn, stan, null, false);
    }
}

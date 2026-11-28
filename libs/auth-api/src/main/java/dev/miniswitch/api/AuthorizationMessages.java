package dev.miniswitch.api;

import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;

/** Conversion entre el modelo canonico (switch-common) y los mensajes protobuf. */
public final class AuthorizationMessages {

    private AuthorizationMessages() {
    }

    public static AuthorizeRequest toProto(AuthorizationRequest r) {
        AuthorizeRequest.Builder b = AuthorizeRequest.newBuilder();
        if (r.replacementAmountMinor() != null) {
            b.setReplacementAmountMinor(r.replacementAmountMinor());
        }
        return b
                .setMti(r.mti())
                .setProcessingCode(r.processingCode())
                .setPanToken(r.panToken().value())
                .setAmountMinor(r.amount().minorUnits())
                .setCurrency(r.amount().currency())
                .setTransmissionDateTime(nz(r.transmissionDateTime()))
                .setStan(r.stan())
                .setLocalTime(nz(r.localTime()))
                .setLocalDate(r.localDate())
                .setRrn(r.rrn())
                .setTerminalId(r.terminalId())
                .setCardAcceptorId(nz(r.cardAcceptorId()))
                .setPinBlockUnderZpk(nz(r.pinBlockUnderZpk()))
                .build();
    }

    /**
     * Valida en la frontera: un request cuya clave de idempotencia (terminal, STAN, fecha local, MTI) o huella no se
     * pueden calcular se rechaza aca con {@link IllegalArgumentException} (el servidor responde INVALID_ARGUMENT), y no
     * adentro del motor y de su transaccion. Lo encontro {@code IssuerGrpcRobustezProperties} (ADR 0028).
     */
    public static AuthorizationRequest fromProto(AuthorizeRequest p) {
        AuthorizationRequest r = new AuthorizationRequest(
                p.getMti(), p.getProcessingCode(), new PanToken(p.getPanToken()),
                Money.of(p.getAmountMinor(), p.getCurrency()),
                emptyToNull(p.getTransmissionDateTime()), p.getStan(), emptyToNull(p.getLocalTime()),
                p.getLocalDate(), p.getRrn(), p.getTerminalId(),
                emptyToNull(p.getCardAcceptorId()), emptyToNull(p.getPinBlockUnderZpk()),
                p.hasReplacementAmountMinor() ? p.getReplacementAmountMinor() : null);
        r.idempotencyKey();
        r.fingerprint();
        return r;
    }

    public static AuthorizeResponse toProto(AuthorizationResponse r) {
        AuthorizeResponse.Builder b = AuthorizeResponse.newBuilder()
                .setResponseCode(r.responseCode().code())
                .setAuthorizationId(nz(r.authorizationId()))
                .setRrn(nz(r.rrn()))
                .setStan(nz(r.stan()));
        if (r.availableBalance() != null) {
            b.setAvailableBalance(r.availableBalance());
        }
        return b.build();
    }

    public static AuthorizationResponse fromProto(AuthorizeResponse p) {
        return new AuthorizationResponse(
                ResponseCode.fromCode(p.getResponseCode()),
                emptyToNull(p.getAuthorizationId()),
                emptyToNull(p.getRrn()),
                emptyToNull(p.getStan()),
                p.hasAvailableBalance() ? p.getAvailableBalance() : null,
                false);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}

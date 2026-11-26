package dev.miniswitch.qr.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Emisor falso: responde segun una funcion y registra lo que recibio. */
final class FakeIssuer implements IssuerPort {

    final List<AuthorizationRequest> authorizations = new ArrayList<>();
    final List<AuthorizationRequest> reversals = new ArrayList<>();
    final List<AuthorizationRequest> credits = new ArrayList<>();
    Function<AuthorizationRequest, Outcome> onAuthorize = r -> approve(r, "AUTH01");
    Function<AuthorizationRequest, Outcome> onReverse = r -> approve(r, "000000");
    Function<AuthorizationRequest, Outcome> onCredit = r -> approve(r, "CRED01");

    static Outcome approve(AuthorizationRequest r, String authId) {
        return new Answered(new AuthorizationResponse(ResponseCode.APPROVED, authId, r.rrn(), r.stan(), 1L, false));
    }

    static Outcome decline(AuthorizationRequest r, ResponseCode code) {
        return new Answered(AuthorizationResponse.declined(code, r));
    }

    @Override
    public synchronized Outcome authorize(AuthorizationRequest request) {
        authorizations.add(request);
        return onAuthorize.apply(request);
    }

    @Override
    public synchronized Outcome reverse(AuthorizationRequest reversal) {
        reversals.add(reversal);
        return onReverse.apply(reversal);
    }

    @Override
    public synchronized Outcome credit(AuthorizationRequest credit) {
        credits.add(credit);
        return onCredit.apply(credit);
    }
}

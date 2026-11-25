package dev.miniswitch.api;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationMessagesTest {

    @Test
    void requestRoundTrip() {
        var req = new AuthorizationRequest("0200", "011000", new PanToken("4111110000001112"),
                Money.of(10_000, "032"), "1125134900", "000123", "104900", "1125",
                "533010000123", "ATM00001", null, "0123456789ABCDEF");
        assertThat(AuthorizationMessages.fromProto(AuthorizationMessages.toProto(req))).isEqualTo(req);
    }

    @Test
    void responseRoundTrip() {
        var ok = new AuthorizationResponse(ResponseCode.APPROVED, "A1B2C3", "533010000123", "000123", 90_000L, false);
        assertThat(AuthorizationMessages.fromProto(AuthorizationMessages.toProto(ok))).isEqualTo(ok);
        var ko = AuthorizationResponse.declined(ResponseCode.INSUFFICIENT_FUNDS, "533010000123", "000123");
        assertThat(AuthorizationMessages.fromProto(AuthorizationMessages.toProto(ko))).isEqualTo(ko);
    }
}

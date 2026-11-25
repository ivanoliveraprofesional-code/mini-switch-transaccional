package dev.miniswitch.common.auth;

import dev.miniswitch.common.iso.Mti;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationRequestTest {

    static AuthorizationRequest sample(String mti, long amount, String transmission) {
        return new AuthorizationRequest(mti, "011000", new PanToken("4111110000001112"),
                Money.of(amount, "032"), transmission, "000123", "104900", "1125",
                "533010000123", "ATM00001", "CAJERO-CENTRO", null);
    }

    @Test
    void repeticionTieneLaMismaClaveYHuella() {
        var original = sample("0200", 10_000, "1125134900");
        var repeat = sample("0201", 10_000, "1125134930");
        assertThat(repeat.idempotencyKey()).isEqualTo(original.idempotencyKey());
        assertThat(repeat.fingerprint()).isEqualTo(original.fingerprint());
    }

    @Test
    void mismoStanConOtroMontoEsColision() {
        var a = sample("0200", 10_000, "1125134900");
        var b = sample("0200", 99_000, "1125134900");
        assertThat(b.idempotencyKey()).isEqualTo(a.idempotencyKey());
        assertThat(b.fingerprint()).isNotEqualTo(a.fingerprint());
    }

    @Test
    void mtiRespuesta() {
        assertThat(new Mti("0200").response().value()).isEqualTo("0210");
        assertThat(new Mti("0421").response().value()).isEqualTo("0430");
        assertThat(new Mti("0800").response().value()).isEqualTo("0810");
        assertThat(new Mti("0201").base()).isEqualTo("0200");
    }
}

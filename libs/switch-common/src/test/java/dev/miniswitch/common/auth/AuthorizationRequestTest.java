package dev.miniswitch.common.auth;

import dev.miniswitch.common.iso.Mti;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /** Regresion (jqwik, IssuerGrpcRobustezProperties): un campo 41 con NUL llegaba al ledger y daba INTERNAL. */
    @Test
    void laTerminalDeLaClaveEsAsciiImprimibleDeHasta8() {
        assertThat(new IdempotencyKey("ATM 0001", "000001", "1125", "0200").terminalId()).isEqualTo("ATM 0001");
        for (String mala : new String[]{"\u0000", "", "        ", "ATM000012", "ATMé0001", "AT\nM"}) {
            assertThatThrownBy(() -> new IdempotencyKey(mala, "000001", "1125", "0200"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("terminal invalida");
        }
    }

    /** Regresion (jqwik): un RRN con U+FFFF llegaba al log del emisor y rompia el reporte XML de surefire (Sonar). */
    @Test
    void elRrnEsAsciiImprimibleDeHasta12() {
        for (String malo : new String[]{"5330\uffff0001", "", "            ", "5330100001234", "AB\tCD"}) {
            assertThatThrownBy(() -> new AuthorizationRequest("0200", "011000", new PanToken("4111110000001112"),
                    Money.of(100, "032"), "1125134900", "000123", "104900", "1125", malo, "ATM00001", "CAJERO", null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("RRN invalido");
        }
        assertThat(dev.miniswitch.common.iso.IsoText.printable("RRN 00000139", 12)).isTrue();
        assertThat(dev.miniswitch.common.iso.IsoText.printable(null, 12)).isFalse();
    }
}

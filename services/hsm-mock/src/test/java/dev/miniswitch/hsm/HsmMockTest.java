package dev.miniswitch.hsm;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.EncryptedPinBlock;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.crypto.PinTranslator;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.NumericChars;
import net.jqwik.api.constraints.Size;
import net.jqwik.api.constraints.StringLength;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HsmMockTest {

    private final HsmMock hsm = HsmMock.withAllDevKeys();
    private final Pan pan = Pan.of("4111111111111111");
    private final KeyAlias tak = KeyAlias.terminalMacKey("ATM00001");
    private final KeyAlias tpk = KeyAlias.terminalPinKey("ATM00001");
    private final KeyAlias zpk = KeyAlias.zonePinKey("switch-issuer");

    @Test
    void formato0VectorConocido() {
        // Vector clasico de ISO 9564 formato 0: PIN 1234, PAN 4111111111111111
        // PIN field 041234FFFFFFFFFF XOR PAN field 0000111111111111 = 041225EEEEEEEEEE
        byte[] block = PinBlockFormat0.encode("1234".toCharArray(), pan);
        assertThat(HexFormat.of().withUpperCase().formatHex(block)).isEqualTo("041225EEEEEEEEEE");
        assertThat(PinBlockFormat0.decode(block, pan)).containsExactly('1', '2', '3', '4');
    }

    @Test
    void macDetectaCualquierCambio() {
        byte[] data = "0200...000000010000...".getBytes(StandardCharsets.US_ASCII);
        byte[] mac = hsm.generateMac(tak, data);
        assertThat(mac).hasSize(8);
        assertThat(hsm.verifyMac(tak, data, mac)).isTrue();

        byte[] tampered = data.clone();
        tampered[10] ^= 1;
        assertThat(hsm.verifyMac(tak, tampered, mac)).isFalse();
        assertThat(hsm.verifyMac(KeyAlias.terminalMacKey("ATM00002"), data, mac)).isFalse();
    }

    @Test
    void macConClaveInexistenteNoVerifica() {
        HsmMock strict = new HsmMock(a -> a.value().equals("tak/ATM00001"));
        byte[] data = {1, 2, 3};
        byte[] mac = strict.generateMac(tak, data);
        assertThat(strict.verifyMac(KeyAlias.terminalMacKey("ROGUE001"), data, mac)).isFalse();
    }

    @Property
    void traduccionPreservaElPin(@ForAll @NumericChars @StringLength(min = 4, max = 12) String pin) {
        EncryptedPinBlock underTpk = hsm.encryptPinAtTerminal(pin.toCharArray(), pan, tpk);
        EncryptedPinBlock underZpk = hsm.translate(underTpk, pan, tpk, zpk);
        assertThat(underZpk).isNotEqualTo(underTpk);
        assertThat(hsm.pinMatches(underZpk, pan, zpk, pin.toCharArray())).isTrue();
    }

    @Test
    void traducirConLaClaveEquivocadaFallaSinFiltrarDatos() {
        EncryptedPinBlock underTpk = hsm.encryptPinAtTerminal("1234".toCharArray(), pan, tpk);
        assertThatThrownBy(() -> hsm.translate(underTpk, pan, KeyAlias.terminalPinKey("ATM00002"), zpk))
                .isInstanceOf(PinTranslator.PinTranslationException.class)
                .hasMessageNotContaining("1234")
                .hasMessageNotContaining(pan.reveal());
    }

    @Test
    void noSePuedeUsarUnaClaveDeMacParaPin() {
        EncryptedPinBlock underTpk = hsm.encryptPinAtTerminal("1234".toCharArray(), pan, tpk);
        assertThatThrownBy(() -> hsm.translate(underTpk, pan, tak, zpk))
                .isInstanceOf(PinTranslator.PinTranslationException.class);
    }

    @Test
    void pinBlockNoSeImprime() {
        EncryptedPinBlock pb = hsm.encryptPinAtTerminal("1234".toCharArray(), pan, tpk);
        assertThat(pb.toString()).doesNotContain(pb.toHex());
    }

    @Property(tries = 50)
    void macSobreDatosArbitrarios(@ForAll @Size(max = 512) byte[] data) {
        assertThat(hsm.verifyMac(tak, data, hsm.generateMac(tak, data))).isTrue();
    }
}

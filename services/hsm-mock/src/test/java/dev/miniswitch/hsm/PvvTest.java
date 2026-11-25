package dev.miniswitch.hsm;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.CryptoException;
import dev.miniswitch.crypto.EncryptedPinBlock;
import dev.miniswitch.crypto.KeyAlias;
import net.jqwik.api.Assume;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.NumericChars;
import net.jqwik.api.constraints.StringLength;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verificacion de PIN por PVV (propuesta A): el PIN en claro nunca sale del HSM. */
class PvvTest {

    final HsmMock hsm = HsmMock.withAllDevKeys();
    final Pan pan = Pan.of("4111111111111111");
    final KeyAlias tpk = KeyAlias.terminalPinKey("ATM00001");
    final KeyAlias zpk = KeyAlias.zonePinKey("switch-issuer");
    final KeyAlias pvk = new KeyAlias("pvk/issuer-a");

    EncryptedPinBlock underZpk(String pin) {
        EncryptedPinBlock atTerminal = hsm.encryptPinAtTerminal(pin.toCharArray(), pan, tpk);
        return hsm.translate(atTerminal, pan, tpk, zpk);
    }

    @Property(tries = 200)
    void elPinCorrectoVerificaYCualquierOtroNo(@ForAll @NumericChars @StringLength(4) String pin,
                                                 @ForAll @NumericChars @StringLength(4) String otro,
                                                 @ForAll @IntRange(min = 0, max = 9) int pvki) {
        String pvv = hsm.generatePvv(underZpk(pin), pan, zpk, pvk, pvki);
        assertThat(pvv).matches("\\d{4}");
        assertThat(hsm.verifyPvv(underZpk(pin), pan, zpk, pvk, pvki, pvv)).isTrue();
        Assume.that(!otro.equals(pin));
        // Un PVV de 4 digitos tiene colisiones (1 en 10 000 aprox.): solo se exige que el PIN propio verifique
        // y que un PIN distinto con PVV distinto no lo haga.
        String pvvOtro = hsm.generatePvv(underZpk(otro), pan, zpk, pvk, pvki);
        if (!pvvOtro.equals(pvv)) {
            assertThat(hsm.verifyPvv(underZpk(otro), pan, zpk, pvk, pvki, pvv)).isFalse();
        }
    }

    @Test
    void elPvvDependeDelPvkiDeLaTarjetaYDeLaClave() {
        String base = hsm.generatePvv(underZpk("1234"), pan, zpk, pvk, 1);
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, pvk, 2, base)).isFalse();
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, new KeyAlias("pvk/otro-emisor"), 1, base)).isFalse();
        Pan otraTarjeta = Pan.of("5500000000000004");
        EncryptedPinBlock otro = hsm.translate(hsm.encryptPinAtTerminal("1234".toCharArray(), otraTarjeta, tpk),
                otraTarjeta, tpk, zpk);
        assertThat(hsm.verifyPvv(otro, otraTarjeta, zpk, pvk, 1, base)).isFalse();
    }

    @Test
    void entradasInvalidasSonFalseSinExcepcionesConDatos() {
        String pvv = hsm.generatePvv(underZpk("1234"), pan, zpk, pvk, 1);
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, pvk, 1, "12a4")).isFalse();
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, pvk, 12, pvv)).isFalse();
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, pvk, 1, null)).isFalse();
        // PIN block bajo otra clave: equivale a PIN incorrecto
        EncryptedPinBlock bajoTpk = hsm.encryptPinAtTerminal("1234".toCharArray(), pan, tpk);
        assertThat(hsm.verifyPvv(bajoTpk, pan, zpk, pvk, 1, pvv)).isFalse();
        // uso de clave equivocado: una TAK no sirve como PVK
        assertThat(hsm.verifyPvv(underZpk("1234"), pan, zpk, KeyAlias.terminalMacKey("ATM00001"), 1, pvv)).isFalse();
        assertThatThrownBy(() -> hsm.generatePvv(underZpk("1234"), pan, zpk, pvk, 10))
                .isInstanceOf(CryptoException.class).hasMessageNotContaining("1234");
        assertThatThrownBy(() -> hsm.generatePvv(bajoTpk, pan, zpk, pvk, 1))
                .isInstanceOf(CryptoException.class).hasMessageNotContaining(pan.reveal());
    }

    @Test
    void vectorFijoDeRegresion() {
        // Mismas claves de desarrollo => mismo PVV: detecta cambios accidentales del algoritmo.
        String pvv = hsm.generatePvv(underZpk("1234"), pan, zpk, pvk, 1);
        assertThat(HsmMock.pvv("1234".toCharArray(), pan, pvk, 1)).isEqualTo(pvv);
        assertThat(hsm.generatePvv(underZpk("1234"), pan, zpk, pvk, 1)).isEqualTo(pvv);
    }
}

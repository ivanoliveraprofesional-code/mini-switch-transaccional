package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import static org.assertj.core.api.Assertions.assertThat;

class TokenFormatProperties {

    @Provide
    Arbitrary<String> pans() {
        return Arbitraries.integers().between(13, 19).flatMap(len ->
                Arbitraries.strings().numeric().ofLength(len - 1).map(p -> p + Luhn.checkDigit(p)));
    }

    @Property(tries = 2000)
    void tokenPreservaBinYUltimos4YNuncaPasaLuhn(@ForAll("pans") String pan) {
        PanToken t = TokenVault.newToken(Pan.of(pan));
        assertThat(t.value()).hasSameSizeAs(pan).isNotEqualTo(pan);
        assertThat(t.bin()).isEqualTo(pan.substring(0, 6));
        assertThat(t.last4()).isEqualTo(pan.substring(pan.length() - 4));
        assertThat(Luhn.isValid(t.value())).isFalse();
    }
}

package dev.miniswitch.common.pan;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.NumericChars;
import net.jqwik.api.constraints.StringLength;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Invariante de seguridad: ningun PAN valido sobrevive al enmascarado, este donde este en el texto.
 */
class PanMaskerProperties {

    @Provide
    Arbitrary<String> pans() {
        return Arbitraries.integers().between(13, 19).flatMap(len ->
                Arbitraries.strings().numeric().ofLength(len - 1)
                        .map(payload -> payload + Luhn.checkDigit(payload)));
    }

    @Provide
    Arbitrary<String> noise() {
        return Arbitraries.strings().withChars("abcxyz =:,;{}\"[]").ofMaxLength(20);
    }

    @Property
    void ningunPanSobreviveAlEnmascarado(@ForAll("pans") String pan,
                                         @ForAll("noise") String before,
                                         @ForAll("noise") String after) {
        String masked = PanMasker.mask(before + pan + after);
        assertThat(masked).doesNotContain(pan);
        assertThat(masked).hasSize(before.length() + pan.length() + after.length());
    }

    @Property
    void panConEspaciosTambienSeEnmascara(@ForAll("pans16") String pan) {
        String spaced = pan.substring(0, 4) + " " + pan.substring(4, 8) + " " + pan.substring(8, 12) + " " + pan.substring(12);
        assertThat(PanMasker.mask("tarjeta " + spaced).replace(" ", "")).doesNotContain(pan);
    }

    @Provide
    Arbitrary<String> pans16() {
        return Arbitraries.strings().numeric().ofLength(15).map(p -> p + Luhn.checkDigit(p));
    }

    @Property
    void dosPanSeguidosSeEnmascaranAmbos(@ForAll("pans16") String a, @ForAll("pans16") String b) {
        String masked = PanMasker.mask(a + b);
        assertThat(masked).doesNotContain(a).doesNotContain(b);
    }

    @Property
    void textoSinDigitosNoCambia(@ForAll("noise") String text) {
        assertThat(PanMasker.mask(text)).isEqualTo(text);
    }

    @Property
    void checkDigitProduceLuhnValido(@ForAll @NumericChars @StringLength(min = 1, max = 30) String payload) {
        assertThat(Luhn.isValid(payload + Luhn.checkDigit(payload))).isTrue();
    }
}

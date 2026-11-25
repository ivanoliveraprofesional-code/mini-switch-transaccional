package dev.miniswitch.common.pan;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PanTest {

    @Test
    void toStringNuncaMuestraElPan() {
        Pan pan = Pan.of("4111111111111111");
        assertThat(pan.toString()).isEqualTo("411111******1111");
        assertThat(pan.bin()).isEqualTo("411111");
        assertThat(pan.last4()).isEqualTo("1111");
    }

    @Test
    void rechazaPanConLuhnInvalido() {
        assertThatThrownBy(() -> Pan.of("4111111111111112")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("4111111111111112");
    }

    @Test
    void tokenNoPuedePasarLuhn() {
        assertThatThrownBy(() -> new PanToken("4111111111111111")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PanToken("4111110000001112").bin()).isEqualTo("411111");
    }

    @Test
    void enmascaraPanDentroDeJson() {
        String json = "{\"pan\":\"5500000000000004\",\"amount\":1000}";
        assertThat(PanMasker.mask(json)).isEqualTo("{\"pan\":\"550000******0004\",\"amount\":1000}");
    }

    @Test
    void noEnmascaraImportesNiTimestamps() {
        String text = "amount=000000010000 ts=1125104900 stan=000123";
        assertThat(PanMasker.mask(text)).isEqualTo(text);
    }
}

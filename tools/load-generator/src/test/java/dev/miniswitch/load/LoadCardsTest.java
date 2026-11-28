package dev.miniswitch.load;

import dev.miniswitch.common.pan.Luhn;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoadCardsTest {

    @Test
    void lasTarjetasSonValidasUnicasYNoChocanConLasDelDemo() {
        Set<String> vistas = new HashSet<>();
        for (int i = 0; i < 2_000; i++) {
            String pan = LoadCards.pan(i);
            assertThat(pan).hasSize(16).startsWith("411111");
            assertThat(Luhn.isValid(pan)).isTrue();
            assertThat(vistas.add(pan)).isTrue();
        }
        assertThat(vistas).doesNotContain("4111111111111111", "5500005555555559");
    }

    @Test
    void cadaTerminalTieneSusTarjetasYMenosQueElUmbralDeD5() {
        assertThat(LoadCards.terminal(1)).isEqualTo("CARGA001").hasSize(8);
        assertThat(LoadCards.cardOf(1, 9)).isLessThan(LoadCards.cardOf(2, 0));
        assertThat(LoadCards.CARDS_PER_TERMINAL).isLessThan(15);
        assertThatThrownBy(() -> LoadCards.terminal(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoadCards.pan(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void losPercentilesYLosInesperados() {
        LoadStats stats = new LoadStats();
        try (LoadStats.Recorder r = stats.recorder()) {
            for (int i = 1; i <= 100; i++) {
                r.record(i == 100 ? "91" : "00", i, "RRN" + i, i * 1_000_000_000L);
            }
        }
        LoadStats.Summary s = stats.summary();
        assertThat(s.operations()).isEqualTo(100);
        assertThat(s.p50()).isEqualTo(50);
        assertThat(s.p99()).isEqualTo(99);
        assertThat(s.max()).isEqualTo(100);
        assertThat(s.unexpected()).isEqualTo(1);
        assertThat(s.rrnsWith91()).containsExactly("RRN100");
        assertThat(s.tps()).isGreaterThan(1.0).isLessThan(1.1);
    }
}

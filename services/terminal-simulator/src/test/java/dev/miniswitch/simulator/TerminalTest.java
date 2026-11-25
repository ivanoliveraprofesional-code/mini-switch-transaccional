package dev.miniswitch.simulator;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class TerminalTest {

    @Test
    void stanEsCiclicoYNuncaCero() {
        AtomicInteger c = new AtomicInteger(999_998);
        assertThat(Terminal.nextStan(c)).isEqualTo("999999");
        assertThat(Terminal.nextStan(c)).isEqualTo("000001");
    }

    @Test
    void rrnTiene12Posiciones() {
        ZonedDateTime t = ZonedDateTime.of(2026, 11, 25, 10, 49, 0, 0, ZoneId.of("America/Argentina/Buenos_Aires"));
        assertThat(Terminal.rrn(t, "000123")).isEqualTo("632910000123").hasSize(12);
    }
}

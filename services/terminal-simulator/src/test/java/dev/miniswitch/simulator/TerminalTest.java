package dev.miniswitch.simulator;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void siElHandshakeTlsFallaLaTerminalNoQuedaConectada() throws Exception {
        // Un "gateway" que no habla TLS: acepta y corta. El constructor tiene que fallar y cerrar su socket.
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket
        try (java.net.ServerSocket server = new java.net.ServerSocket(0)) {
            Thread t = Thread.ofVirtual().start(() -> {
                try (java.net.Socket s = server.accept()) {
                    s.getOutputStream().write(new byte[] {0x15, 0x03, 0x03, 0, 2, 2, 40});
                } catch (java.io.IOException ignored) {
                    // el cliente corta primero
                }
            });
            assertThatThrownBy(() -> new Terminal("ATM00001", "localhost", server.getLocalPort(), 5_000, 1,
                    java.time.Clock.systemUTC(), javax.net.ssl.SSLContext.getDefault()))
                    .isInstanceOf(java.io.IOException.class);
            t.join(5_000);
        }
    }
}

package dev.miniswitch.terminal;

import dev.miniswitch.common.terminal.TerminalStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TerminalStatusBoardTest {

    static TerminalStatusEvent ev(String id, TerminalStatus s, String... reasons) {
        return new TerminalStatusEvent(id, s, List.of(reasons), Instant.parse("2026-11-27T12:00:00Z"), "test");
    }

    @Test
    void unaTerminalSinEstadoEstaActivaYSoloLaActivaAdmite() {
        TerminalStatusBoard b = TerminalStatusBoard.standalone();
        assertThat(b.status("ATM00001")).isEqualTo(TerminalStatus.ACTIVE);
        assertThat(b.admits("ATM00001")).isTrue();
        b.apply(ev("ATM00001", TerminalStatus.QUARANTINED, "D1"));
        assertThat(b.admits("ATM00001")).isFalse();
        assertThat(b.admits("ATM00002")).isTrue();
        assertThat(b.last("ATM00001")).get().extracting(TerminalStatusEvent::reasons).isEqualTo(List.of("D1"));
    }

    @Test
    void losOyentesSeEnteranSoloDeLosCambiosYRevokedEsAbsorbente() {
        TerminalStatusBoard b = TerminalStatusBoard.standalone();
        List<TerminalStatus> vistos = new ArrayList<>();
        b.onChange(e -> vistos.add(e.status()));
        b.apply(ev("ATM00001", TerminalStatus.QUARANTINED, "D3"));
        b.apply(ev("ATM00001", TerminalStatus.QUARANTINED, "D4")); // sin cambio de estado
        b.apply(ev("ATM00001", TerminalStatus.ACTIVE));
        b.apply(ev("ATM00001", TerminalStatus.REVOKED));
        b.apply(ev("ATM00001", TerminalStatus.ACTIVE)); // teorema 9a: no sale de REVOKED
        assertThat(vistos).containsExactly(TerminalStatus.QUARANTINED, TerminalStatus.ACTIVE, TerminalStatus.REVOKED);
        assertThat(b.status("ATM00001")).isEqualTo(TerminalStatus.REVOKED);
    }

    @Test
    void unOyenteQueFallaNoCortaALosDemas() {
        TerminalStatusBoard b = TerminalStatusBoard.standalone();
        List<String> vistos = new ArrayList<>();
        b.onChange(e -> {
            throw new IllegalStateException("boom");
        });
        b.onChange(e -> vistos.add(e.terminalId()));
        b.apply(ev("ATM00002", TerminalStatus.QUARANTINED, "OPS"));
        assertThat(vistos).containsExactly("ATM00002");
    }

    @Test
    void hastaLeerElTopicNoEstaAlDia() throws Exception {
        TerminalStatusBoard b = new TerminalStatusBoard();
        assertThat(b.caughtUp()).isFalse();
        assertThat(b.awaitCaughtUp(Duration.ofMillis(50))).isFalse();
        b.markCaughtUp();
        assertThat(b.awaitCaughtUp(Duration.ofMillis(50))).isTrue();
    }

    @Test
    void elEventoViajaEnJsonYNoAceptaCamposFaltantes() {
        var json = JsonMapper.builder().build();
        TerminalStatusEvent e = ev("ATM00001", TerminalStatus.QUARANTINED, "D1", "D2");
        assertThat(json.readValue(json.writeValueAsString(e), TerminalStatusEvent.class)).isEqualTo(e);
        assertThatThrownBy(() -> new TerminalStatusEvent(" ", TerminalStatus.ACTIVE, null, Instant.now(), "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new TerminalStatusEvent("A", TerminalStatus.ACTIVE, null, Instant.now(), "x").reasons()).isEmpty();
        assertThat(TerminalStatusPublisher.none().publish(e)).isTrue();
    }
}

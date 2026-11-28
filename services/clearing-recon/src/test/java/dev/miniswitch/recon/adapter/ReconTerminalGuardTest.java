package dev.miniswitch.recon.adapter;

import dev.miniswitch.common.terminal.TerminalStatus;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.terminal.TerminalStatusBoard;
import dev.miniswitch.terminal.TerminalStatusEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0030: D6 y las acciones de operaciones respetan la maquina de estados y no se dan por hechas sin Kafka. */
class ReconTerminalGuardTest {

    final TerminalStatusBoard board = TerminalStatusBoard.standalone();
    final List<TerminalStatusEvent> published = new ArrayList<>();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final Clock clock = Clock.fixed(Instant.parse("2026-11-28T05:00:00Z"), ZoneOffset.UTC);
    final ReconTerminalGuard guard = new ReconTerminalGuard(board, e -> published.add(e), clock, meters);

    static ReconException money(String terminal) {
        return new ReconException("DEBITO_SIN_DISPENSADO", "c", terminal, "000001", "rrn", 100L, null);
    }

    @Test
    void d6PoneEnCuarentenaYPublicaConElMotivo() {
        guard.afterRun(LocalDate.of(2026, 11, 27), List.of(money("ATM00001"), money("ATM00001")));
        assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
        assertThat(published).singleElement().satisfies(e -> {
            assertThat(e.reasons()).containsExactly("D6");
            assertThat(e.source()).isEqualTo("clearing-recon");
            assertThat(e.at()).isEqualTo(clock.instant());
        });
        assertThat(meters.counter("switch_terminal_quarantine", "reason", "D6").count()).isEqualTo(1);
        // repetir la corrida no vuelve a publicar (ya esta en cuarentena)
        guard.afterRun(LocalDate.of(2026, 11, 27), List.of(money("ATM00001"), money("ATM00001")));
        assertThat(published).hasSize(1);
    }

    @Test
    void unaTerminalRevocadaNoSeLiberaNiSeVuelveAPonerEnCuarentena() {
        board.apply(new TerminalStatusEvent("ATM00002", TerminalStatus.REVOKED, List.of(), clock.instant(), "ops"));
        assertThat(guard.release("ATM00002")).isEqualTo(ReconTerminalGuard.Outcome.NOT_ALLOWED);
        assertThat(guard.quarantine("ATM00002")).isEqualTo(ReconTerminalGuard.Outcome.NOT_ALLOWED);
        guard.afterRun(LocalDate.of(2026, 11, 27), List.of(money("ATM00002"), money("ATM00002")));
        assertThat(board.status("ATM00002")).isEqualTo(TerminalStatus.REVOKED);
        assertThat(published).isEmpty();
    }

    @Test
    void sinKafkaLaAccionNoSeDaPorHecha() {
        ReconTerminalGuard sinKafka = new ReconTerminalGuard(board, e -> false, clock, meters);
        assertThat(sinKafka.quarantine("ATM00003")).isEqualTo(ReconTerminalGuard.Outcome.NOT_PUBLISHED);
        assertThat(board.status("ATM00003")).as("el gateway no se enteraria: no se aplica").isEqualTo(TerminalStatus.ACTIVE);
    }
}

package dev.miniswitch.recon.adapter;

import dev.miniswitch.common.terminal.TerminalStatus;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.TerminalMoneyRule;
import dev.miniswitch.terminal.TerminalStatusBoard;
import dev.miniswitch.terminal.TerminalStatusEvent;
import dev.miniswitch.terminal.TerminalStatusPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Lado de la conciliacion del aislamiento de terminales (ADR 0030): aplica D6 despues de cada corrida y ejecuta las
 * acciones de operaciones (cuarentena y release manuales). Toda transicion se valida contra la maquina de estados
 * ({@link TerminalStatus#next}, teorema 9): un release de una terminal revocada no existe.
 */
public final class ReconTerminalGuard {

    private static final Logger log = LoggerFactory.getLogger(ReconTerminalGuard.class);
    static final String SOURCE = "clearing-recon";

    /** Resultado de una accion de operaciones. */
    public enum Outcome { APPLIED, NOT_ALLOWED, NOT_PUBLISHED }

    private final TerminalStatusBoard board;
    private final TerminalStatusPublisher publisher;
    private final Clock clock;
    private final MeterRegistry meters;

    public ReconTerminalGuard(TerminalStatusBoard board, TerminalStatusPublisher publisher, Clock clock,
                              MeterRegistry meters) {
        this.board = board;
        this.publisher = publisher;
        this.clock = clock;
        this.meters = meters;
    }

    /** D6: cuarentena de las terminales con diferencias de dinero en el dia. */
    public void afterRun(LocalDate day, List<ReconException> exceptions) {
        for (String terminal : TerminalMoneyRule.suspects(exceptions)) {
            if (board.status(terminal) == TerminalStatus.ACTIVE) {
                log.warn("terminal {} en CUARENTENA por la conciliacion del {}: {} o mas diferencias de dinero (D6)",
                        terminal, day, TerminalMoneyRule.THRESHOLD);
                meters.counter("switch_terminal_quarantine", "reason", "D6").increment();
                apply(terminal, TerminalStatus.Event.QUARANTINE, List.of("D6"), SOURCE);
            }
        }
    }

    /** Operaciones pone una terminal en cuarentena a mano (motivo {@code OPS}). */
    public Outcome quarantine(String terminalId) {
        return apply(terminalId, TerminalStatus.Event.QUARANTINE, List.of("OPS"), "ops");
    }

    /** Operaciones levanta la cuarentena: solo desde QUARANTINED (teorema 9d). */
    public Outcome release(String terminalId) {
        return apply(terminalId, TerminalStatus.Event.RELEASE, List.of(), "ops");
    }

    public Optional<TerminalStatusEvent> status(String terminalId) {
        return board.last(terminalId);
    }

    public TerminalStatus current(String terminalId) {
        return board.status(terminalId);
    }

    private Outcome apply(String terminalId, TerminalStatus.Event event, List<String> reasons, String source) {
        Optional<TerminalStatus> next = board.status(terminalId).next(event);
        if (next.isEmpty()) {
            return Outcome.NOT_ALLOWED;
        }
        TerminalStatusEvent e = new TerminalStatusEvent(terminalId, next.get(), reasons, clock.instant(), source);
        if (!publisher.publish(e)) {
            // Sin Kafka no hay forma de que el gateway se entere: la accion no se da por hecha.
            return Outcome.NOT_PUBLISHED;
        }
        board.apply(e);
        log.warn("terminal {}: {} por {} ({})", terminalId, next.get(), source, reasons);
        return Outcome.APPLIED;
    }
}

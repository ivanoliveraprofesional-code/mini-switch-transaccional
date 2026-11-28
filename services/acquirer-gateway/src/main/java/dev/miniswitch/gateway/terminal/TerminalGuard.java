package dev.miniswitch.gateway.terminal;

import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.terminal.TerminalStatus;
import dev.miniswitch.gateway.processing.TerminalPolicy;
import dev.miniswitch.terminal.TerminalStatusBoard;
import dev.miniswitch.terminal.TerminalStatusEvent;
import dev.miniswitch.terminal.TerminalStatusPublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cuarentena automatica del gateway (ADR 0030): junta las senales del procesador y del servidor TCP, le pregunta al
 * {@link TerminalRiskDetector} y, si dispara, pone a la terminal en cuarentena <b>local en el acto</b> (el tablero avisa
 * al servidor, que corta sus conexiones) y la publica en {@code terminal.status} para las demas instancias y qr-service.
 * Si Kafka no acepta, se reintenta en segundo plano: la cuarentena local ya rige.
 */
public final class TerminalGuard implements TerminalPolicy {

    private static final Logger log = LoggerFactory.getLogger(TerminalGuard.class);
    static final String SOURCE = "acquirer-gateway";

    private final TerminalStatusBoard board;
    private final TerminalRiskDetector detector;
    private final TerminalStatusPublisher publisher;
    private final Clock clock;
    private final MeterRegistry meters;
    private final Duration retryEvery;
    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();

    public TerminalGuard(TerminalStatusBoard board, TerminalRiskDetector detector, TerminalStatusPublisher publisher,
                         Clock clock, MeterRegistry meters) {
        this(board, detector, publisher, clock, meters, Duration.ofSeconds(2));
    }

    TerminalGuard(TerminalStatusBoard board, TerminalRiskDetector detector, TerminalStatusPublisher publisher,
                  Clock clock, MeterRegistry meters, Duration retryEvery) {
        this.board = board;
        this.detector = detector;
        this.publisher = publisher;
        this.clock = clock;
        this.meters = meters == null ? new SimpleMeterRegistry() : meters;
        this.retryEvery = retryEvery;
    }

    public TerminalStatusBoard board() {
        return board;
    }

    @Override
    public boolean admits(String terminalId) {
        return board.admits(terminalId);
    }

    /** D1: una conexion nueva de la terminal desde {@code ip}, con otras abiertas desde {@code otherOpenIps}. */
    public void connection(String terminalId, String ip, Set<String> otherOpenIps) {
        handle(detector.onConnection(terminalId, ip, otherOpenIps), "D1");
    }

    @Override
    public void identityMismatch(String certTerminalId) {
        handle(detector.onIdentityMismatch(certTerminalId), "D2");
    }

    @Override
    public void macFailure(String terminalId) {
        handle(detector.onMacFailure(terminalId), "D3");
    }

    @Override
    public void authorized(String terminalId, String panToken, ResponseCode responseCode) {
        if (responseCode == ResponseCode.DUPLICATE_TRANSMISSION) {
            handle(detector.onDuplicateCollision(terminalId), "D4");
        }
        if (panToken != null) {
            handle(detector.onCard(terminalId, panToken), "D5");
        }
    }

    private void handle(Optional<TerminalRiskDetector.Verdict> verdict, String rule) {
        Counter.builder("switch_terminal_signal").description("senales del detector de terminal comprometida")
                .tag("rule", rule).register(meters).increment();
        verdict.ifPresent(this::quarantine);
    }

    private void quarantine(TerminalRiskDetector.Verdict v) {
        if (board.status(v.terminalId()) != TerminalStatus.ACTIVE) {
            return; // ya en cuarentena o revocada
        }
        TerminalStatusEvent e = new TerminalStatusEvent(v.terminalId(), TerminalStatus.QUARANTINED,
                List.copyOf(new java.util.TreeSet<>(v.reasons())), clock.instant(), SOURCE);
        log.warn("terminal {} en CUARENTENA por el detector (motivos {}): no opera hasta que operaciones la libere",
                v.terminalId(), e.reasons());
        for (String r : e.reasons()) {
            Counter.builder("switch_terminal_quarantine").description("cuarentenas automaticas por motivo")
                    .tag("reason", r).register(meters).increment();
        }
        board.apply(e);
        background.submit(() -> publishUntilAccepted(e));
    }

    private void publishUntilAccepted(TerminalStatusEvent e) {
        while (!publisher.publish(e)) {
            log.error("la cuarentena de {} no llego a Kafka: se reintenta (rige localmente)", e.terminalId());
            try {
                Thread.sleep(retryEvery.toMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Para cerrar en orden al apagar (tests). */
    void shutdown() {
        background.shutdownNow();
    }
}

package dev.miniswitch.terminal;

import dev.miniswitch.common.terminal.TerminalStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Estado actual de cada terminal (ADR 0030), en memoria. Lo alimenta {@link KafkaTerminalStatusFeed} desde el topic
 * compactado y, en la instancia que detecta, la cuarentena local (sin esperar el ida y vuelta por Kafka).
 *
 * <p>Una terminal que no aparece esta ACTIVE. Hasta que el feed no termino de leer el topic desde el principio, el
 * tablero no esta {@link #caughtUp() al dia}: quien atiende terminales no debe aceptarlas antes (un reinicio no puede
 * "olvidar" una cuarentena).
 */
public final class TerminalStatusBoard {

    private static final Logger log = LoggerFactory.getLogger(TerminalStatusBoard.class);

    private final Map<String, TerminalStatusEvent> current = new ConcurrentHashMap<>();
    private final CountDownLatch caughtUp = new CountDownLatch(1);
    private final java.util.List<Consumer<TerminalStatusEvent>> listeners = new CopyOnWriteArrayList<>();

    public TerminalStatus status(String terminalId) {
        TerminalStatusEvent e = current.get(terminalId);
        return e == null ? TerminalStatus.ACTIVE : e.status();
    }

    public Optional<TerminalStatusEvent> last(String terminalId) {
        return Optional.ofNullable(current.get(terminalId));
    }

    /** Solo una terminal ACTIVE puede mover dinero ({@code Switch.Terminal.admits}). */
    public boolean admits(String terminalId) {
        return status(terminalId).admits();
    }

    /**
     * Aplica una foto de estado. REVOKED es absorbente (teorema 9a): una foto posterior no saca a la terminal de
     * REVOKED. Los oyentes se enteran solo si el estado cambio.
     */
    public void apply(TerminalStatusEvent e) {
        TerminalStatusEvent[] previous = new TerminalStatusEvent[1];
        current.compute(e.terminalId(), (id, old) -> {
            previous[0] = old;
            if (old != null && old.status() == TerminalStatus.REVOKED) {
                return old;
            }
            return e;
        });
        TerminalStatus before = previous[0] == null ? TerminalStatus.ACTIVE : previous[0].status();
        TerminalStatus after = status(e.terminalId());
        if (before != after) {
            log.warn("terminal {}: {} -> {} ({}, motivos {})", e.terminalId(), before, after, e.source(), e.reasons());
            for (Consumer<TerminalStatusEvent> l : listeners) {
                try {
                    l.accept(current.get(e.terminalId()));
                } catch (RuntimeException ex) {
                    log.error("un oyente del estado de terminales fallo", ex);
                }
            }
        }
    }

    /** Se llama cada vez que una terminal cambia de estado. */
    public void onChange(Consumer<TerminalStatusEvent> listener) {
        listeners.add(listener);
    }

    void markCaughtUp() {
        if (caughtUp.getCount() > 0) {
            log.info("estado de terminales al dia: {} con estado no ACTIVE", current.values().stream()
                    .filter(v -> v.status() != TerminalStatus.ACTIVE).count());
            caughtUp.countDown();
        }
    }

    public boolean caughtUp() {
        return caughtUp.getCount() == 0;
    }

    /** Espera a que el tablero este al dia. {@code false} si vencio el plazo. */
    public boolean awaitCaughtUp(Duration timeout) throws InterruptedException {
        return caughtUp.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Solo tests y modo sin Kafka: el tablero arranca al dia y vacio. */
    public static TerminalStatusBoard standalone() {
        TerminalStatusBoard b = new TerminalStatusBoard();
        b.markCaughtUp();
        return b;
    }
}

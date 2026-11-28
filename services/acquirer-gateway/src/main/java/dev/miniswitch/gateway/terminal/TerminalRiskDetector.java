package dev.miniswitch.gateway.terminal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Detector de terminal comprometida por reglas con puntaje (spec {@code docs/specs/terminal-comprometida.md}, ADR 0030).
 * Funcion de las senales y del reloj: sin E/S, determinista con un reloj fijo.
 *
 * <ul>
 *   <li>D1 certificado clonado (dos conexiones abiertas desde IP distintas) y D2 identidad suplantada: cuarentena en el
 *   acto.</li>
 *   <li>D3 MAC invalido (+2), D4 repeticion alterada / 94 (+4), D5 mas de {@link #MAX_CARDS} tarjetas distintas en la
 *   ventana (+1 por cada una de mas). Al llegar a {@link #THRESHOLD} en la ventana de {@link #WINDOW}: cuarentena.</li>
 * </ul>
 * Despues de disparar, el puntaje de la terminal vuelve a cero (la cuarentena ya esta; un release empieza limpio).
 */
public final class TerminalRiskDetector {

    public static final Duration WINDOW = Duration.ofMinutes(10);
    public static final int THRESHOLD = 10;
    public static final int MAX_CARDS = 15;
    static final int MAC_POINTS = 2;
    static final int COLLISION_POINTS = 4;

    /** Lo que el detector decidio: cuarentena con sus motivos (reglas D1..D5 que aportaron). */
    public record Verdict(String terminalId, Set<String> reasons) {
        public Verdict {
            reasons = Set.copyOf(reasons);
        }
    }

    private record Point(Instant at, String rule, int points) {
    }

    private record Card(Instant at, String token) {
    }

    private static final class State {
        final Deque<Point> points = new ArrayDeque<>();
        final Deque<Card> cards = new ArrayDeque<>();
    }

    private final Clock clock;
    private final Map<String, State> byTerminal = new HashMap<>();

    public TerminalRiskDetector(Clock clock) {
        this.clock = clock;
    }

    /** D1: la terminal abre una conexion desde {@code ip} con otras abiertas desde {@code otherOpenIps}. */
    public synchronized Optional<Verdict> onConnection(String terminalId, String ip, Set<String> otherOpenIps) {
        boolean cloned = otherOpenIps.stream().anyMatch(other -> !other.equals(ip));
        return cloned ? fire(terminalId, Set.of("D1")) : Optional.empty();
    }

    /** D2: el certificado de {@code certTerminalId} mando mensajes en nombre de otra terminal. */
    public synchronized Optional<Verdict> onIdentityMismatch(String certTerminalId) {
        return fire(certTerminalId, Set.of("D2"));
    }

    /** D3. */
    public synchronized Optional<Verdict> onMacFailure(String terminalId) {
        return add(terminalId, "D3", MAC_POINTS);
    }

    /** D4: misma clave de idempotencia con otra huella (el emisor respondio 94). */
    public synchronized Optional<Verdict> onDuplicateCollision(String terminalId) {
        return add(terminalId, "D4", COLLISION_POINTS);
    }

    /** D5: una tarjeta (token) que opero en la terminal. */
    public synchronized Optional<Verdict> onCard(String terminalId, String panToken) {
        Instant now = clock.instant();
        State s = byTerminal.computeIfAbsent(terminalId, k -> new State());
        prune(s, now);
        s.cards.addLast(new Card(now, panToken));
        long distinct = s.cards.stream().map(Card::token).distinct().count();
        if (distinct > MAX_CARDS && s.cards.stream().filter(c -> c.token().equals(panToken)).count() == 1) {
            return add(terminalId, "D5", 1);
        }
        return Optional.empty();
    }

    /** Puntaje actual de la terminal en la ventana (para metricas y tests). */
    public synchronized int score(String terminalId) {
        State s = byTerminal.get(terminalId);
        if (s == null) {
            return 0;
        }
        prune(s, clock.instant());
        return s.points.stream().mapToInt(Point::points).sum();
    }

    private Optional<Verdict> add(String terminalId, String rule, int points) {
        Instant now = clock.instant();
        State s = byTerminal.computeIfAbsent(terminalId, k -> new State());
        prune(s, now);
        s.points.addLast(new Point(now, rule, points));
        int total = s.points.stream().mapToInt(Point::points).sum();
        if (total < THRESHOLD) {
            return Optional.empty();
        }
        Set<String> reasons = new LinkedHashSet<>();
        s.points.forEach(p -> reasons.add(p.rule()));
        return fire(terminalId, reasons);
    }

    private Optional<Verdict> fire(String terminalId, Set<String> reasons) {
        byTerminal.remove(terminalId);
        return Optional.of(new Verdict(terminalId, reasons));
    }

    private static void prune(State s, Instant now) {
        Instant from = now.minus(WINDOW);
        while (!s.points.isEmpty() && !s.points.peekFirst().at().isAfter(from)) {
            s.points.removeFirst();
        }
        while (!s.cards.isEmpty() && !s.cards.peekFirst().at().isAfter(from)) {
            s.cards.removeFirst();
        }
    }
}

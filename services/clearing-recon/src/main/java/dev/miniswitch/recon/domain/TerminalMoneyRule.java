package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.ReconException;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Regla D6 del detector de terminal comprometida (spec {@code docs/specs/terminal-comprometida.md}, ADR 0030): una
 * terminal con {@link #THRESHOLD} o mas diferencias de dinero en el dia (debito sin dispensado o dispensado sin debito)
 * va a cuarentena. Llega tarde (al cierre), pero ve lo que las reglas en linea del gateway no ven: billetes que salen o
 * no salen distinto de lo que el switch autorizo. Funcion pura de las excepciones de la conciliacion.
 */
public final class TerminalMoneyRule {

    public static final int THRESHOLD = 2;
    static final Set<String> MONEY = Set.of("DEBITO_SIN_DISPENSADO", "DISPENSADO_SIN_DEBITO");

    private TerminalMoneyRule() {
    }

    /** Terminales sospechosas del dia, en orden (determinista). */
    public static Set<String> suspects(List<ReconException> exceptions) {
        Map<String, Long> byTerminal = exceptions.stream()
                .filter(e -> e.terminalId() != null && MONEY.contains(e.kind()))
                .collect(Collectors.groupingBy(ReconException::terminalId, Collectors.counting()));
        return byTerminal.entrySet().stream().filter(e -> e.getValue() >= THRESHOLD).map(Map.Entry::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
    }
}

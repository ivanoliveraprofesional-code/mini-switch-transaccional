package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import dev.miniswitch.recon.domain.Model.TerminalReport.Kind;
import dev.miniswitch.recon.domain.Model.TerminalReport.Line;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Conciliacion tripartita (spec M5): ledger ↔ eventos ↔ reportes de terminal. Funcion pura: mismos hechos, mismas
 * excepciones y decisiones (la corrida se puede repetir).
 */
public final class Reconciler {

    public record Result(List<ReconException> exceptions, List<QrDecision> qrDecisions) {
    }

    private final String qrAcquirerTerminal;

    public Reconciler(String qrAcquirerTerminal) {
        this.qrAcquirerTerminal = qrAcquirerTerminal;
    }

    /**
     * @param holds     holds del ledger con fecha de negocio D (cualquier estado)
     * @param events    eventos HoldPlaced con fecha de negocio D
     * @param reports   reportes de terminal del dia D, por terminal
     * @param qrOpen    sesiones QR abiertas
     */
    public Result reconcile(LocalDate day, Collection<LedgerHold> holds, Collection<HoldEvent> events,
                            Map<String, TerminalReport> reports, Collection<QrSession> qrOpen) {
        List<ReconException> out = new ArrayList<>();
        cardWithdrawals(holds, reports, out);
        events(holds, events, out);
        for (LedgerHold h : holds) {
            if (h.standIn() && h.active()) {
                out.add(new ReconException("STIP_SIN_COBERTURA", "hold de STIP no capturado por falta de fondos: cobranza",
                        h.terminalId(), h.stan(), h.rrn(), h.amountMinor(), null));
            }
        }
        List<QrDecision> decisions = qr(qrOpen, reports, out);
        return new Result(List.copyOf(out), List.copyOf(decisions));
    }

    private void cardWithdrawals(Collection<LedgerHold> holds, Map<String, TerminalReport> reports,
                                 List<ReconException> out) {
        Map<String, List<LedgerHold>> byTerminal = new HashMap<>();
        for (LedgerHold h : holds) {
            if (!h.terminalId().trim().equals(qrAcquirerTerminal)) {
                byTerminal.computeIfAbsent(h.terminalId().trim(), t -> new ArrayList<>()).add(h);
            }
        }
        Set<String> terminals = new TreeSet<>(byTerminal.keySet());
        reports.values().forEach(r -> terminals.add(r.terminalId()));
        for (String terminal : terminals) {
            List<LedgerHold> hs = byTerminal.getOrDefault(terminal, List.of());
            TerminalReport report = reports.get(terminal);
            if (report == null) {
                long total = hs.stream().filter(h -> !"RELEASED".equals(h.status())).mapToLong(LedgerHold::amountMinor).sum();
                out.add(new ReconException("TERMINAL_SIN_REPORTE", "no se puede conciliar: pedir el journal de la terminal",
                        terminal, null, null, total, hs.size() + " holds"));
                continue;
            }
            Map<String, Line> lines = new HashMap<>();
            for (Line l : report.lines()) {
                if (l.kind() == Kind.WITHDRAWAL) {
                    lines.merge(l.stan(), l, (a, b) -> new Line(Kind.WITHDRAWAL, a.stan(), null,
                            Math.addExact(a.amountMinor(), b.amountMinor())));
                }
            }
            Set<String> matched = new HashSet<>();
            for (LedgerHold h : hs) {
                Line l = lines.get(h.stan());
                matched.add(h.stan());
                long dispensed = l == null ? 0 : l.amountMinor();
                boolean debited = !"RELEASED".equals(h.status());
                long debit = debited ? h.amountMinor() : 0;
                if (debited && dispensed == 0) {
                    out.add(new ReconException("DEBITO_SIN_DISPENSADO", "la terminal no dispenso: corresponde devolucion",
                            terminal, h.stan(), h.rrn(), debit, null));
                } else if (dispensed > 0 && dispensed < debit) {
                    out.add(new ReconException("DISPENSADO_PARCIAL", "falto el reverso parcial (campo 95)", terminal,
                            h.stan(), h.rrn(), debit - dispensed, "debitado " + debit + ", dispensado " + dispensed));
                } else if (dispensed > debit) {
                    out.add(new ReconException("DISPENSADO_SIN_DEBITO",
                            "reverso posterior al dispensado o mensaje perdido: perdida", terminal, h.stan(), h.rrn(),
                            dispensed - debit, "debitado " + debit + ", dispensado " + dispensed));
                }
            }
            for (Line l : lines.values()) {
                if (!matched.contains(l.stan()) && l.amountMinor() > 0) {
                    out.add(new ReconException("DISPENSADO_SIN_DEBITO",
                            "la terminal dispenso y el emisor no tiene la operacion", terminal, l.stan(), null,
                            l.amountMinor(), null));
                }
            }
        }
    }

    private static void events(Collection<LedgerHold> holds, Collection<HoldEvent> events, List<ReconException> out) {
        Map<UUID, HoldEvent> byHold = new HashMap<>();
        events.forEach(e -> byHold.put(e.holdId(), e));
        Set<UUID> inLedger = new HashSet<>();
        for (LedgerHold h : holds) {
            inLedger.add(h.holdId());
            if (!byHold.containsKey(h.holdId())) {
                out.add(new ReconException("EVENTO_FALTANTE", "outbox demorado o perdido", h.terminalId(), h.stan(),
                        h.rrn(), h.amountMinor(), "hold " + h.holdId()));
            }
        }
        for (HoldEvent e : events) {
            if (!inLedger.contains(e.holdId())) {
                out.add(new ReconException("EVENTO_HUERFANO", "evento sin hold en el ledger: otro entorno o ledger manipulado",
                        null, null, null, null, "hold " + e.holdId()));
            }
        }
    }

    private static List<QrDecision> qr(Collection<QrSession> open, Map<String, TerminalReport> reports,
                                       List<ReconException> out) {
        List<QrDecision> decisions = new ArrayList<>();
        for (QrSession s : open) {
            TerminalReport report = s.terminalId() == null ? null : reports.get(s.terminalId());
            if (report == null) {
                out.add(new ReconException("QR_SIN_CONFIRMAR", "sin evidencia de la terminal: no se libera ni se acredita",
                        s.terminalId(), s.stan(), s.rrn(), s.amountMinor(), "sesion " + s.sessionId()));
                continue;
            }
            long reported = report.lines().stream().filter(l -> s.sessionId().equals(l.qrSession()))
                    .mapToLong(Line::amountMinor).sum();
            if ("WITHDRAWAL".equals(s.kind()) && "AUTHORIZED".equals(s.state())) {
                // En parte: qr-service cierra DISPENSED y reversa la diferencia (campo 95) antes de la captura, asi que
                // no queda DISPENSADO_PARCIAL. De mas: se captura lo autorizado y el exceso es una perdida.
                if (reported <= 0) {
                    decisions.add(new QrDecision(s.sessionId(), "NOT_DISPENSED", null));
                } else if (reported < s.amountMinor()) {
                    decisions.add(new QrDecision(s.sessionId(), "DISPENSED", null, reported));
                } else {
                    decisions.add(new QrDecision(s.sessionId(), "DISPENSED", null));
                    if (reported > s.amountMinor()) {
                        out.add(new ReconException("DISPENSADO_SIN_DEBITO",
                                "la terminal dispenso mas que lo autorizado por QR: perdida", s.terminalId(), s.stan(),
                                s.rrn(), reported - s.amountMinor(), "sesion " + s.sessionId()));
                    }
                }
            } else if ("DEPOSIT".equals(s.kind()) && "PENDING_VERIFICATION".equals(s.state())) {
                decisions.add(reported > 0 ? new QrDecision(s.sessionId(), "VERIFIED", reported)
                        : new QrDecision(s.sessionId(), "REJECTED", null));
            }
        }
        return decisions;
    }
}

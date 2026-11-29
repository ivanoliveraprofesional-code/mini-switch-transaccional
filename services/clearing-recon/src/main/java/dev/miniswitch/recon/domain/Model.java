package dev.miniswitch.recon.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Hechos que la conciliacion compara (spec M5). Todos con tokens: la conciliacion nunca ve un PAN. */
public final class Model {

    private Model() {
    }

    /** Hold tal como esta en el ledger del emisor (fuente de verdad de la plata). */
    public record LedgerHold(UUID holdId, String accountId, long amountMinor, LocalDate businessDate, String rrn,
                             String terminalId, String stan, String status, boolean standIn, Long captureSeq) {
        public boolean captured() {
            return "CAPTURED".equals(status);
        }

        public boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    /** Evento HoldPlaced del event store (Kafka ledger.events): aporta token y codigo de autorizacion. */
    public record HoldEvent(UUID holdId, String panToken, String authorizationId, LocalDate businessDate) {
    }

    /** Journal electronico de una terminal para un dia: lo que dice que dispenso o recibio. */
    public record TerminalReport(String terminalId, LocalDate businessDate, List<Line> lines) {

        public enum Kind { WITHDRAWAL, QR_WITHDRAWAL, QR_DEPOSIT }

        /**
         * @param stan      STAN del 0200 de la terminal (retiros con tarjeta)
         * @param qrSession sesion QR (operaciones QR)
         * @param amountMinor dispensado (retiro) o arqueo del deposito
         */
        public record Line(Kind kind, String stan, UUID qrSession, long amountMinor) {
        }

        public TerminalReport {
            lines = List.copyOf(lines);
            for (Line l : lines) {
                if (l.amountMinor() < 0) {
                    throw new IllegalArgumentException("importe negativo en el reporte");
                }
                if (l.kind() == Kind.WITHDRAWAL ? l.stan() == null || !l.stan().matches("\\d{6}") : l.qrSession() == null) {
                    throw new IllegalArgumentException("renglon de reporte incompleto");
                }
            }
        }

        /** Huella del contenido: un reporte es inmutable (mismo contenido = idempotente, otro = conflicto). */
        public String fingerprint() {
            String canonical = terminalId + "|" + businessDate + "|" + lines.stream()
                    .map(l -> l.kind() + ":" + l.stan() + ":" + l.qrSession() + ":" + l.amountMinor())
                    .sorted().collect(Collectors.joining(","));
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Sesion QR abierta (AUTHORIZED o PENDING_VERIFICATION) segun qr-service. */
    public record QrSession(UUID sessionId, String kind, String state, String terminalId, String acquirerTerminal,
                            String stan, String rrn, long amountMinor, Long countedMinor) {
    }

    /** Diferencia encontrada, con su causa probable. */
    public record ReconException(String kind, String cause, String terminalId, String stan, String rrn,
                                 Long amountMinor, String detail) {
    }

    /**
     * Decision sobre una sesion QR abierta, con la evidencia del reporte de la terminal. {@code dispensedMinor}: una
     * extraccion DISPENSED en parte (qr-service reversa la diferencia, spec qr-reverso-parcial); null = todo.
     */
    public record QrDecision(UUID sessionId, String outcome, Long verifiedMinor, Long dispensedMinor) {

        public QrDecision(UUID sessionId, String outcome, Long verifiedMinor) {
            this(sessionId, outcome, verifiedMinor, null);
        }
    }

    /** Resultado del clearing del emisor. */
    public record CaptureSummary(int captured, long capturedAmountMinor, int uncovered, long uncoveredAmountMinor,
                                 int alreadyCaptured) {
    }

    /** Ancla externa de la cadena del ledger. */
    /**
     * Cabezas del ledger (ADR 0033): la de la cadena v1 (congelada) y la de cada cadena v2, con el seq global del
     * journal que es cabeza. Una cadena v2 todavia vacia tiene la cabeza v1.
     */
    public record ChainHeads(Anchor v1, java.util.Map<Integer, Anchor> chains) {

        /** Lo que se ancla: cada cabeza una vez, sin el genesis (seq 0 no es un journal). */
        public List<Anchor> anchors() {
            java.util.Map<Long, Anchor> bySeq = new java.util.TreeMap<>();
            bySeq.put(v1.seq(), v1);
            chains.values().forEach(a -> bySeq.put(a.seq(), a));
            return bySeq.values().stream().filter(a -> a.seq() > 0).toList();
        }

        public java.util.Map<Integer, String> hashes() {
            java.util.Map<Integer, String> h = new java.util.TreeMap<>();
            chains.forEach((c, a) -> h.put(c, a.entryHash()));
            return h;
        }

        /** El seq del journal mas nuevo de todo el ledger. */
        public long latestSeq() {
            return chains.values().stream().mapToLong(Anchor::seq).max().orElse(v1.seq());
        }
    }

    public record Anchor(long seq, String entryHash) {
    }
}

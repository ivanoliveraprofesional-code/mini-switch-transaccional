package dev.miniswitch.recon.domain;

import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Puertos de la conciliacion (adaptadores en {@code dev.miniswitch.recon.adapter}). */
public final class Ports {

    private Ports() {
    }

    /** Emisor: clearing del dia (rpc Capture). */
    public interface IssuerClearing {
        /** @param excluded "terminal/stan" de holds que no se capturan */
        CaptureSummary capture(LocalDate day, Collection<String> excluded);
    }

    /** Ledger del emisor, de solo lectura (rol recon_ro). */
    public interface LedgerReader {
        List<LedgerHold> holdsOf(LocalDate businessDate);

        /** Holds capturados por journals CAPTURE con fecha de negocio D (con el seq del journal). */
        List<LedgerHold> capturedOn(LocalDate businessDate);

        /** Journals con seq mayor a {@code afterSeq}, en orden, reconstruidos para recalcular el hash. */
        List<PostedJournal> journalsAfter(long afterSeq, int max);

        Optional<String> entryHashAt(long seq);

        /** Cabezas guardadas de la cadena v1 y de las 16 cadenas v2 (ADR 0033). */
        Model.ChainHeads heads();

        /**
         * {@code work} sobre UNA foto del ledger (todas sus lecturas ven el mismo estado). La verificacion de la cadena
         * lee cabezas y journals por separado mientras el emisor sigue operando: sin foto, un journal que entra en el
         * medio se ve como una cabeza que no coincide (falso LEDGER_INVALIDO).
         */
        default <T> T consistent(java.util.function.Supplier<T> work) {
            return work.get();
        }
    }

    /** Sesiones QR (qr-service, endpoints internos). */
    public interface QrPort {
        List<QrSession> open();

        void decide(QrDecision decision);

        /** Entrega ya los reversos/creditos encolados. */
        int relay();

        /** "terminal/stan" (ante el emisor) de extracciones que no se pueden capturar. */
        List<String> notCapturable();
    }

    /** Base propia de la conciliacion. */
    public interface ReconStore {
        void saveEvent(UUID eventId, String type, String payloadJson);

        List<HoldEvent> holdEventsOf(LocalDate businessDate);

        Map<UUID, HoldEvent> holdEvents(Collection<UUID> holdIds);

        /** Guarda el reporte; devuelve false si ya habia uno distinto para esa terminal y dia. */
        boolean saveReport(TerminalReport report);

        Map<String, TerminalReport> reportsOf(LocalDate businessDate);

        List<Anchor> anchors();

        void saveAnchor(Anchor anchor, LocalDate businessDate);

        /** Reemplaza las excepciones del dia (la corrida es repetible). */
        void replaceExceptions(LocalDate businessDate, List<ReconException> exceptions);

        List<ReconException> exceptionsOf(LocalDate businessDate);

        void saveRun(RunSummary run);

        Optional<RunSummary> runOf(LocalDate businessDate);
    }

    /** Destino del archivo de clearing (en AWS: S3 con object lock). */
    public interface FileSink {
        void write(String name, String content);
    }

    /** Un journal de la base no se puede ni reconstruir (p. ej. desbalanceado): el ledger fue manipulado. */
    public static final class CorruptLedgerException extends RuntimeException {
        public CorruptLedgerException(long seq, String reason) {
            super("journal corrupto en el seq " + seq + ": " + reason);
        }
    }

    public record RunSummary(LocalDate businessDate, boolean chainValid, String chainReason, Anchor anchor,
                             CaptureSummary capture, String fileName, String fileSha256, int fileLines,
                             long fileTotalMinor, int exceptions, int qrDecisions) {
    }
}

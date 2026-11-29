package dev.miniswitch.recon.domain;

import dev.miniswitch.issuer.ledger.ShardedChainVerifier;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Ports.RunSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Corrida diaria de clearing y conciliacion (spec M5). El orden importa por la plata:
 * <ol>
 *   <li>Cerrar las sesiones QR con evidencia y entregar sus reversos: un reverso despues de capturar ya no devuelve
 *       nada (teorema 8c).</li>
 *   <li>Capturar en el emisor, excluyendo las extracciones QR sin confirmar o con reverso pendiente.</li>
 *   <li>Verificar la cadena de hash de forma independiente (mismo formato canonico, rol de solo lectura) y que las
 *       anclas anteriores sigan iguales. Si no verifica: excepcion critica y NO se emite archivo.</li>
 *   <li>Anclar la cabeza, emitir el archivo y conciliar.</li>
 * </ol>
 * Repetible: correrla dos veces el mismo dia no captura nada nuevo y produce el mismo archivo.
 */
public final class DailyClearing {

    private static final Logger log = LoggerFactory.getLogger(DailyClearing.class);
    static final int VERIFY_BATCH = 5_000;

    private final Ports.IssuerClearing issuer;
    private final Ports.LedgerReader ledger;
    private final Ports.QrPort qr;
    private final Ports.ReconStore store;
    private final Ports.FileSink files;
    private final Reconciler reconciler;

    public DailyClearing(Ports.IssuerClearing issuer, Ports.LedgerReader ledger, Ports.QrPort qr,
                         Ports.ReconStore store, Ports.FileSink files, Reconciler reconciler) {
        this.issuer = issuer;
        this.ledger = ledger;
        this.qr = qr;
        this.store = store;
        this.files = files;
        this.reconciler = reconciler;
    }

    public RunSummary run(LocalDate day) {
        var reports = store.reportsOf(day);

        // 1) QR: decisiones con evidencia + entrega de sus reversos/creditos antes de capturar
        var open = qr.open();
        var preliminary = reconciler.reconcile(day, List.of(), List.of(), reports, open);
        for (QrDecision d : preliminary.qrDecisions()) {
            qr.decide(d);
        }
        qr.relay();

        // 2) Captura sin las extracciones QR que todavia no se pueden liquidar
        CaptureSummary capture = issuer.capture(day, qr.notCapturable());

        // 3) Cadena de hash
        ChainCheck chain = verifyChain();
        List<ReconException> exceptions = new ArrayList<>();
        if (!chain.valid()) {
            log.error("LEDGER_INVALIDO en la conciliacion de {}: {}", day, chain.reason());
            exceptions.add(new ReconException("LEDGER_INVALIDO", "manipulacion retroactiva del ledger", null, null,
                    null, null, chain.reason()));
            store.replaceExceptions(day, exceptions);
            RunSummary run = new RunSummary(day, false, chain.reason(), chain.head(), capture, null, null, 0, 0,
                    exceptions.size(), preliminary.qrDecisions().size());
            store.saveRun(run);
            return run;
        }
        chain.anchors().forEach(a -> store.saveAnchor(a, day));

        // 4) Archivo + conciliacion tripartita
        List<LedgerHold> captured = ledger.capturedOn(day);
        var events = store.holdEvents(captured.stream().map(LedgerHold::holdId).toList());
        ClearingFile.Rendered file = ClearingFile.render(day, captured, events, chain.head());
        files.write(file.name(), file.content());

        var result = reconciler.reconcile(day, ledger.holdsOf(day), store.holdEventsOf(day), reports, qr.open());
        exceptions.addAll(result.exceptions());
        exceptions.sort(Comparator.comparing(ReconException::kind).thenComparing(e -> String.valueOf(e.terminalId()))
                .thenComparing(e -> String.valueOf(e.stan())));
        store.replaceExceptions(day, exceptions);

        RunSummary run = new RunSummary(day, true, "ok", chain.head(), capture, file.name(), file.sha256(),
                file.lines(), file.totalMinor(), exceptions.size(), preliminary.qrDecisions().size());
        store.saveRun(run);
        log.info("conciliacion {}: {} capturados, archivo {} ({} renglones, sha256 {}), {} excepciones", day,
                capture.captured(), file.name(), file.lines(), file.sha256(), exceptions.size());
        return run;
    }

    /** {@code head}: el ancla de la corrida (seq mas nuevo, raiz Merkle); {@code anchors}: cada cabeza a guardar. */
    record ChainCheck(boolean valid, String reason, Anchor head, List<Anchor> anchors) {
    }

    /**
     * Dos chequeos complementarios: (1) se recalcula TODA la cadena desde el genesis (detecta un asiento viejo con el
     * contenido cambiado aunque nadie toque los hashes guardados); (2) los entry_hash anclados siguen iguales (detecta
     * una cadena reescrita entera con hashes recalculados, que (1) solo no ve).
     */
    ChainCheck verifyChain() {
        return ledger.consistent(this::verifyChainNow);
    }

    private ChainCheck verifyChainNow() {
        Model.ChainHeads heads = ledger.heads();
        Anchor summary = new Anchor(heads.latestSeq(), heads.v1().entryHash());
        List<Anchor> anchors = store.anchors();
        for (Anchor a : anchors) {
            String now = ledger.entryHashAt(a.seq()).orElse(null);
            if (!a.entryHash().equals(now)) {
                return new ChainCheck(false, "el ancla del seq " + a.seq() + " ya no coincide", summary, List.of());
            }
        }
        // ADR 0033: la cadena v1 desde el genesis y cada cadena v2 desde la cabeza v1, todo desde el principio.
        ShardedChainVerifier v = new ShardedChainVerifier();
        long after = 0;
        while (true) {
            List<PostedJournal> batch;
            try {
                batch = ledger.journalsAfter(after, VERIFY_BATCH);
            } catch (Ports.CorruptLedgerException e) {
                return new ChainCheck(false, e.getMessage(), summary, List.of());
            }
            if (batch.isEmpty()) {
                break;
            }
            batch.forEach(v::accept);
            after = batch.getLast().seq();
        }
        var r = v.resultAgainst(heads.v1().entryHash(), heads.hashes());
        // El ancla de la corrida (archivo y clearing_run): el seq mas nuevo y la raiz Merkle de las 16 cabezas.
        return new ChainCheck(r.valid(), r.reason(), new Anchor(heads.latestSeq(), r.root()), heads.anchors());
    }
}

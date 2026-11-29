package dev.miniswitch.recon.domain;

import dev.miniswitch.issuer.ledger.HashChain;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.Posting;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Orquestacion de la corrida diaria con puertos falsos: orden seguro, cadena, ancla, archivo y repetibilidad. */
class DailyClearingTest {

    static final LocalDate D = LocalDate.of(2026, 11, 25);
    static final Instant NOW = Instant.parse("2026-11-25T23:00:00Z");

    final List<String> calls = new ArrayList<>();
    final List<PostedJournal> chain = new ArrayList<>();
    final List<LedgerHold> holds = new ArrayList<>();
    final List<QrSession> open = new ArrayList<>();
    final Map<String, String> files = new LinkedHashMap<>();
    final FakeStore store = new FakeStore();
    List<String> excludedSeen;
    DailyClearing clearing;

    @BeforeEach
    void setUp() {
        append(Journal.funding("ACC-1", 50_000, "alta", D, NOW));
        append(Journal.hold("ACC-1", 10_000, "RRN000001", D, NOW));
        append(Journal.capture(10_000, "RRN000001", D, NOW));
        holds.add(new LedgerHold(UUID.randomUUID(), "ACC-1", 10_000, D, "RRN000001", "ATM00001", "000001", "CAPTURED",
                false, 3L));
        store.events.add(new HoldEvent(holds.getFirst().holdId(), "4111110000001112", "AUTH01", D));
        store.reports.put("ATM00001", new TerminalReport("ATM00001", D,
                List.of(new TerminalReport.Line(TerminalReport.Kind.WITHDRAWAL, "000001", null, 10_000))));
        clearing = new DailyClearing(issuer(), ledger(), qr(), store, files::put, new Reconciler("QRSRV001"));
    }

    void append(Journal j) {
        PostedJournal last = chain.isEmpty() ? null : chain.getLast();
        chain.add(HashChain.link(last == null ? HashChain.GENESIS : last.entryHash(), last == null ? 0 : last.seq(), j));
    }

    @Test
    void unaCorridaLimpiaCapturaVerificaAnclaEmiteElArchivoYNoTieneExcepciones() {
        var run = clearing.run(D);
        assertThat(run.chainValid()).isTrue();
        assertThat(run.exceptions()).isZero();
        // ADR 0033: el ancla de la corrida es (seq mas nuevo, raiz Merkle de las 16 cabezas); se guarda cada cabeza.
        // Este ledger es todo v1: las 16 cadenas tienen la cabeza v1.
        String head = chain.getLast().entryHash();
        assertThat(run.anchor()).isEqualTo(new Anchor(3,
                HashChain.merkleRoot(java.util.Collections.nCopies(HashChain.CHAINS, head))));
        assertThat(store.anchors).containsExactly(new Anchor(3, head));
        String file = files.get("clearing-20261125.csv");
        assertThat(file).startsWith(ClearingFile.HEADER).contains(",ATM00001,000001,RRN000001,4111110000001112,AUTH01,10000")
                .contains("TRAILER,count=1,total_minor=10000,anchor_seq=3");
        assertThat(file).doesNotContain("4111111111111111");
    }

    @Test
    void lasExtraccionesQrSeCierranYSusReversosSeEntreganAntesDeCapturar() {
        var s = new QrSession(UUID.randomUUID(), "WITHDRAWAL", "AUTHORIZED", "ATM00001", "QRSRV001", "000777",
                "RRN000000777", 3_000, null);
        open.add(s); // el reporte de ATM00001 no la incluye: NOT_DISPENSED
        clearing.run(D);
        assertThat(calls).containsSubsequence("decide:" + s.sessionId() + ":NOT_DISPENSED", "relay", "notCapturable",
                "capture");
        assertThat(excludedSeen).containsExactly("QRSRV001/000777");
    }

    @Test
    void repetirLaCorridaDaElMismoArchivoYLasMismasExcepciones() {
        var first = clearing.run(D);
        String file = files.get(first.fileName());
        var second = clearing.run(D);
        assertThat(second.fileSha256()).isEqualTo(first.fileSha256());
        assertThat(files.get(second.fileName())).isEqualTo(file);
        assertThat(store.exceptions.get(D)).isEqualTo(List.of());
    }

    @Test
    void unaManipulacionDelLedgerSeDetectaYNoSeEmiteArchivo() {
        clearing.run(D); // ancla el seq 3
        // se reescribe el journal 2 (otro importe) recalculando toda la cadena: consistente, pero no con el ancla
        PostedJournal j2 = chain.get(1);
        Journal altered = new Journal(j2.journal().journalId(), j2.journal().kind(), j2.journal().reference(), D,
                j2.journal().createdAt(), List.of(new Posting("ACC-1", -1), new Posting("SYS-HOLDS", 1)));
        List<Journal> js = new ArrayList<>(chain.stream().map(PostedJournal::journal).toList());
        js.set(1, altered);
        chain.clear();
        js.forEach(this::append);
        files.clear();
        var run = clearing.run(D);
        assertThat(run.chainValid()).isFalse();
        assertThat(run.chainReason()).contains("ancla");
        assertThat(files).isEmpty();
        assertThat(store.exceptions.get(D)).extracting(ReconException::kind).containsExactly("LEDGER_INVALIDO");
    }

    @Test
    void unAsientoViejoAlteradoSinTocarLosHashesTambienSeDetecta() {
        clearing.run(D); // ancla el seq 3
        PostedJournal j1 = chain.getFirst();
        Journal altered = new Journal(j1.journal().journalId(), j1.journal().kind(), j1.journal().reference(), D,
                j1.journal().createdAt(), List.of(new Posting("ACC-1", 49_999), new Posting("SYS-FUNDING", -49_999)));
        chain.set(0, new PostedJournal(altered, j1.seq(), j1.prevHash(), j1.entryHash())); // hashes guardados intactos
        var run = clearing.run(D);
        assertThat(run.chainValid()).isFalse();
        assertThat(run.chainReason()).contains("entry_hash");
    }

    @Test
    void unJournalCorruptoTambienEsLedgerInvalido() {
        corrupt = true;
        var run = clearing.run(D);
        assertThat(run.chainValid()).isFalse();
        assertThat(run.chainReason()).contains("corrupto");
    }

    boolean corrupt;

    Ports.IssuerClearing issuer() {
        return (day, excluded) -> {
            calls.add("capture");
            excludedSeen = List.copyOf(excluded);
            return new CaptureSummary(1, 10_000, 0, 0, 0);
        };
    }

    Ports.LedgerReader ledger() {
        return new Ports.LedgerReader() {
            public List<LedgerHold> holdsOf(LocalDate d) {
                return holds;
            }

            public List<LedgerHold> capturedOn(LocalDate d) {
                return holds.stream().filter(LedgerHold::captured).toList();
            }

            public List<PostedJournal> journalsAfter(long after, int max) {
                if (corrupt) {
                    throw new Ports.CorruptLedgerException(after + 1, "desbalanceado");
                }
                return chain.stream().filter(j -> j.seq() > after).limit(max).toList();
            }

            public Optional<String> entryHashAt(long seq) {
                return chain.stream().filter(j -> j.seq() == seq).map(PostedJournal::entryHash).findFirst();
            }

            public Model.ChainHeads heads() {
                // como la base: cabeza v1 (ultimo v1) y la ultima de cada cadena v2 (las vacias, la v1)
                PostedJournal lastV1 = chain.stream().filter(j -> !j.v2()).reduce((x, y) -> y).orElse(null);
                Anchor v1 = lastV1 == null ? new Anchor(0, HashChain.GENESIS)
                        : new Anchor(lastV1.seq(), lastV1.entryHash());
                java.util.Map<Integer, Anchor> chains = new java.util.TreeMap<>();
                for (int c = 0; c < HashChain.CHAINS; c++) {
                    chains.put(c, v1);
                }
                chain.stream().filter(PostedJournal::v2)
                        .forEach(j -> chains.put(j.chain(), new Anchor(j.seq(), j.entryHash())));
                return new Model.ChainHeads(v1, chains);
            }
        };
    }

    Ports.QrPort qr() {
        return new Ports.QrPort() {
            public List<QrSession> open() {
                return open;
            }

            public void decide(QrDecision d) {
                calls.add("decide:" + d.sessionId() + ":" + d.outcome());
            }

            public int relay() {
                calls.add("relay");
                return 0;
            }

            public List<String> notCapturable() {
                calls.add("notCapturable");
                return open.stream().map(s -> s.acquirerTerminal() + "/" + s.stan()).toList();
            }
        };
    }

    static final class FakeStore implements Ports.ReconStore {
        final List<HoldEvent> events = new ArrayList<>();
        final Map<String, TerminalReport> reports = new HashMap<>();
        final List<Anchor> anchors = new ArrayList<>();
        final Map<LocalDate, List<ReconException>> exceptions = new HashMap<>();
        final Map<LocalDate, Ports.RunSummary> runs = new HashMap<>();

        public void saveEvent(UUID id, String type, String json) {
        }

        public List<HoldEvent> holdEventsOf(LocalDate d) {
            return events;
        }

        public Map<UUID, HoldEvent> holdEvents(Collection<UUID> ids) {
            Map<UUID, HoldEvent> m = new HashMap<>();
            events.stream().filter(e -> ids.contains(e.holdId())).forEach(e -> m.put(e.holdId(), e));
            return m;
        }

        public boolean saveReport(TerminalReport r) {
            return reports.putIfAbsent(r.terminalId(), r) == null;
        }

        public Map<String, TerminalReport> reportsOf(LocalDate d) {
            return reports;
        }

        public List<Anchor> anchors() {
            return anchors;
        }

        public void saveAnchor(Anchor a, LocalDate d) {
            if (!anchors.contains(a)) {
                anchors.add(a);
            }
        }

        public void replaceExceptions(LocalDate d, List<ReconException> e) {
            exceptions.put(d, List.copyOf(e));
        }

        public List<ReconException> exceptionsOf(LocalDate d) {
            return exceptions.getOrDefault(d, List.of());
        }

        public void saveRun(Ports.RunSummary run) {
            runs.put(run.businessDate(), run);
        }

        public Optional<Ports.RunSummary> runOf(LocalDate d) {
            return Optional.ofNullable(runs.get(d));
        }
    }
}

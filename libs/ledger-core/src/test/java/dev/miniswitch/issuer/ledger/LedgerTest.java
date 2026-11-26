package dev.miniswitch.issuer.ledger;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 25);
    private static final Instant NOW = Instant.parse("2026-11-25T13:49:00.123456789Z");

    @Test
    void journalDesbalanceadoNoSePuedeConstruir() {
        assertThatThrownBy(() -> new Journal(UUID.randomUUID(), JournalKind.HOLD, "x", DAY, NOW,
                List.of(new Posting("ACC-1", -100), new Posting(SystemAccounts.HOLDS, 99))))
                .isInstanceOf(Journal.UnbalancedJournalException.class);
        assertThatThrownBy(() -> new Journal(UUID.randomUUID(), JournalKind.HOLD, "x", DAY, NOW,
                List.of(new Posting("ACC-1", 100))))
                .isInstanceOf(Journal.UnbalancedJournalException.class);
    }

    @Test
    void overflowNoBalanceaPorAccidente() {
        assertThatThrownBy(() -> new Journal(UUID.randomUUID(), JournalKind.HOLD, "x", DAY, NOW,
                List.of(new Posting("A", Long.MAX_VALUE), new Posting("B", Long.MAX_VALUE), new Posting("C", 2))))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void createdAtSeTruncaAMicrosegundos() {
        Journal j = Journal.hold("ACC-1", 100, "r", DAY, NOW);
        assertThat(j.createdAt()).isEqualTo(Instant.parse("2026-11-25T13:49:00.123456Z"));
    }

    @Test
    void cadenaValidaVerificaYCualquierManipulacionSeDetecta() {
        List<PostedJournal> chain = new ArrayList<>();
        String prev = HashChain.GENESIS;
        for (int i = 0; i < 5; i++) {
            PostedJournal pj = HashChain.link(prev, i, Journal.hold("ACC-1", 100 + i, "rrn" + i, DAY, NOW));
            chain.add(pj);
            prev = pj.entryHash();
        }
        assertThat(verify(chain).valid()).isTrue();
        assertThat(verify(chain).headHash()).isEqualTo(prev);

        // 1) cambiar un importe historico (balanceado) manteniendo los hashes guardados
        PostedJournal orig = chain.get(2);
        Journal altered = new Journal(orig.journal().journalId(), orig.journal().kind(), orig.journal().reference(),
                DAY, orig.journal().createdAt(),
                List.of(new Posting("ACC-1", -999), new Posting(SystemAccounts.HOLDS, 999)));
        List<PostedJournal> tampered = new ArrayList<>(chain);
        tampered.set(2, new PostedJournal(altered, orig.seq(), orig.prevHash(), orig.entryHash()));
        assertThat(verify(tampered).valid()).isFalse();
        assertThat(verify(tampered).firstBrokenSeq()).contains(3L);

        // 2) borrar un journal
        List<PostedJournal> deleted = new ArrayList<>(chain);
        deleted.remove(1);
        assertThat(verify(deleted).valid()).isFalse();

        // 3) recalcular toda la cadena despues de manipular: consistente internamente, pero no con el ancla
        List<PostedJournal> rewritten = new ArrayList<>();
        String p = HashChain.GENESIS;
        for (int i = 0; i < chain.size(); i++) {
            Journal j = i == 2 ? altered : chain.get(i).journal();
            PostedJournal pj = HashChain.link(p, i, j);
            rewritten.add(pj);
            p = pj.entryHash();
        }
        ChainVerifier v = new ChainVerifier();
        rewritten.forEach(v::accept);
        assertThat(v.result().valid()).isTrue();
        assertThat(v.resultAgainstAnchor(prev).valid()).isFalse();
    }

    @Test
    void laVerificacionIncrementalDesdeUnAnclaDetectaUnaCadenaQueNoEncadena() {
        List<PostedJournal> chain = new ArrayList<>();
        String prev = HashChain.GENESIS;
        for (int i = 0; i < 4; i++) {
            PostedJournal pj = HashChain.link(prev, i, Journal.capture(100 + i, "rrn" + i, DAY, NOW));
            chain.add(pj);
            prev = pj.entryHash();
        }
        ChainVerifier ok = ChainVerifier.fromAnchor(2, chain.get(1).entryHash());
        ok.accept(chain.get(2));
        ok.accept(chain.get(3));
        assertThat(ok.result().valid()).isTrue();
        assertThat(ok.result().headHash()).isEqualTo(prev);

        ChainVerifier wrongAnchor = ChainVerifier.fromAnchor(2, chain.get(0).entryHash());
        wrongAnchor.accept(chain.get(2));
        assertThat(wrongAnchor.result().valid()).isFalse();
        assertThat(wrongAnchor.result().reason()).contains("prev_hash");

        ChainVerifier gap = ChainVerifier.fromAnchor(1, chain.get(0).entryHash());
        gap.accept(chain.get(2));
        assertThat(gap.result().reason()).contains("seq");
    }

    @Test
    void serializacionCanonicaEscapaSeparadores() {
        Journal a = new Journal(UUID.fromString("00000000-0000-0000-0000-000000000001"), JournalKind.HOLD,
                "a|b", DAY, NOW, List.of(new Posting("X", 1), new Posting("Y", -1)));
        Journal b = new Journal(UUID.fromString("00000000-0000-0000-0000-000000000001"), JournalKind.HOLD,
                "a", DAY, NOW, List.of(new Posting("X", 1), new Posting("Y", -1)));
        assertThat(HashChain.canonical(1, a)).isNotEqualTo(HashChain.canonical(1, b));
    }

    private static ChainVerifier.Result verify(List<PostedJournal> chain) {
        ChainVerifier v = new ChainVerifier();
        chain.forEach(v::accept);
        return v.result();
    }
}

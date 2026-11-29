package dev.miniswitch.issuer.ledger;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0033: cadena v1 congelada + 16 cadenas v2 que siguen desde su cabeza. */
class ShardedChainTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 28);
    static final Instant NOW = Instant.parse("2026-11-28T13:49:00.123456Z");

    /** Arma un ledger: n journals v1 y despues journals v2 de varias cuentas, encadenados como lo haria el emisor. */
    static final class Ledger {
        final List<PostedJournal> all = new ArrayList<>();
        final Map<Integer, String> heads = new HashMap<>();
        final Map<Integer, Long> chainSeq = new HashMap<>();
        String v1Head = HashChain.GENESIS;
        long seq;

        Ledger v1(int n) {
            for (int i = 0; i < n; i++) {
                PostedJournal pj = HashChain.link(v1Head, seq, Journal.funding("ACC-" + i, 100 + i, "f" + i, DAY, NOW));
                all.add(pj);
                v1Head = pj.entryHash();
                seq = pj.seq();
            }
            return this;
        }

        Ledger v2(Journal j) {
            int c = HashChain.chainOf(j);
            seq += 3; // la secuencia global puede tener huecos
            PostedJournal pj = HashChain.linkV2(heads.getOrDefault(c, v1Head), c, chainSeq.getOrDefault(c, 0L), seq, j);
            all.add(pj);
            heads.put(c, pj.entryHash());
            chainSeq.put(c, pj.chainSeq());
            return this;
        }

        ShardedChainVerifier.Result verify() {
            ShardedChainVerifier v = new ShardedChainVerifier();
            all.forEach(v::accept);
            return v.resultAgainst(v1Head, heads);
        }
    }

    static Ledger sample() {
        Ledger l = new Ledger().v1(3);
        for (int i = 0; i < 40; i++) {
            l.v2(Journal.hold("ACC-" + (i % 7), 10 + i, "rrn" + i, DAY, NOW));
        }
        return l.v2(Journal.capture(500, "rrn-cap", DAY, NOW));
    }

    @Test
    void unLedgerV1SeguidoDeCadenasV2Verifica() {
        Ledger l = sample();
        var r = l.verify();
        assertThat(r.valid()).as(r.reason()).isTrue();
        assertThat(r.journals()).isEqualTo(44);
        assertThat(r.heads()).hasSize(HashChain.CHAINS);
        assertThat(r.heads().values().stream().distinct().count()).as("varias cadenas en uso").isGreaterThan(2);
    }

    @Test
    void todosLosJournalsDeUnaCuentaVanALaMismaCadenaYLaCapturaPorSuReferencia() {
        int c = HashChain.chainOf(Journal.hold("ACC-7", 1, "a", DAY, NOW));
        assertThat(HashChain.chainOf(Journal.holdRelease("ACC-7", 1, "b", DAY, NOW))).isEqualTo(c);
        assertThat(HashChain.chainOf(Journal.funding("ACC-7", 9, "c", DAY, NOW))).isEqualTo(c);
        assertThat(HashChain.chainOf(Journal.capture(1, "x", DAY, NOW)))
                .isEqualTo(HashChain.chainOf(Journal.capture(2, "x", DAY, NOW)));
        assertThat(c).isBetween(0, HashChain.CHAINS - 1);
    }

    @Test
    void cambiarElContenidoDeUnJournalV2SeDetecta() {
        Ledger l = sample();
        PostedJournal pj = l.all.get(20);
        Journal j = pj.journal();
        Journal tocado = new Journal(j.journalId(), j.kind(), j.reference(), j.businessDate(), j.createdAt(),
                List.of(new Posting(j.postings().get(0).accountId(), j.postings().get(0).amount() - 1),
                        new Posting(j.postings().get(1).accountId(), j.postings().get(1).amount() + 1)));
        l.all.set(20, new PostedJournal(tocado, pj.seq(), pj.prevHash(), pj.entryHash(), pj.chain(), pj.chainSeq()));
        assertThat(l.verify().valid()).isFalse();
        assertThat(l.verify().reason()).contains("entry_hash");
    }

    @Test
    void borrarOReordenarDentroDeUnaCadenaSeDetecta() {
        Ledger borrado = sample();
        int c = borrado.all.get(10).chain();
        borrado.all.remove(borrado.all.stream().filter(p -> p.v2() && p.chain() == c).findFirst().orElseThrow());
        assertThat(borrado.verify().valid()).isFalse();

        Ledger otraCadena = sample();
        PostedJournal pj = otraCadena.all.get(15);
        otraCadena.all.set(15, new PostedJournal(pj.journal(), pj.seq(), pj.prevHash(), pj.entryHash(),
                (pj.chain() + 1) % HashChain.CHAINS, pj.chainSeq()));
        assertThat(otraCadena.verify().valid()).as("mover un journal de cadena").isFalse();
    }

    @Test
    void tocarLaCadenaV1RompeTodoYUnV1DespuesDeUnV2Tambien() {
        Ledger l = sample();
        PostedJournal first = l.all.getFirst();
        l.all.set(0, new PostedJournal(Journal.funding("ACC-X", 1, "f", DAY, NOW), first.seq(), first.prevHash(),
                first.entryHash()));
        assertThat(l.verify().valid()).isFalse();

        Ledger tarde = sample();
        tarde.all.add(HashChain.link(tarde.v1Head, 999, Journal.funding("ACC-Y", 1, "z", DAY, NOW)));
        assertThat(tarde.verify().reason()).contains("v1 despues");
    }

    @Test
    void unaCabezaGuardadaDistintaSeDetecta() {
        Ledger l = sample();
        ShardedChainVerifier v = new ShardedChainVerifier();
        l.all.forEach(v::accept);
        Map<Integer, String> otras = new HashMap<>(l.heads);
        otras.put(otras.keySet().iterator().next(), HashChain.GENESIS);
        assertThat(v.resultAgainst(l.v1Head, otras).valid()).isFalse();
        assertThat(v.resultAgainst(HashChain.GENESIS, l.heads).valid()).isFalse();
    }

    @Test
    void laRaizMerkleCambiaConCualquierCabezaYEsDeterminista() {
        List<String> heads = new ArrayList<>();
        for (int i = 0; i < HashChain.CHAINS; i++) {
            heads.add(String.format("%064x", i));
        }
        String root = HashChain.merkleRoot(heads);
        assertThat(HashChain.merkleRoot(List.copyOf(heads))).isEqualTo(root).hasSize(64);
        heads.set(11, String.format("%064x", 99));
        assertThat(HashChain.merkleRoot(heads)).isNotEqualTo(root);
        assertThat(HashChain.merkleRoot(List.of(HashChain.GENESIS))).isEqualTo(HashChain.GENESIS);
        assertThat(HashChain.merkleRoot(heads.subList(0, 3))).hasSize(64);
    }

    /** El formato v1 no se cambia nunca (CLAUDE.md): este hash tiene que seguir siendo este. */
    @Test
    void elFormatoV1NoCambio() {
        Journal j = new Journal(UUID.fromString("00000000-0000-0000-0000-000000000001"), JournalKind.FUNDING, "alta",
                DAY, NOW, List.of(new Posting("ACC-1", 100), new Posting(SystemAccounts.FUNDING, -100)));
        assertThat(HashChain.canonical(1, j)).startsWith("v1|1|00000000-0000-0000-0000-000000000001|FUNDING|alta|");
        assertThat(HashChain.canonicalV2(5, 1, j)).startsWith("v2|5|1|00000000-0000-0000-0000-000000000001|");
        assertThat(HashChain.next(HashChain.GENESIS, 1, j)).isNotEqualTo(HashChain.nextV2(HashChain.GENESIS, 0, 1, j));
    }
}

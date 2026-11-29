package dev.miniswitch.issuer.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Verifica el ledger entero (ADR 0033): la cadena v1 desde el genesis y cada una de las 16 cadenas v2 desde la cabeza
 * final de v1. Se alimenta en orden de {@code seq} global; dentro de una cadena {@code chainSeq} tiene que ser contiguo
 * (la secuencia global puede tener huecos: sale de una secuencia de Postgres sin lock). Todo journal v1 tiene que venir
 * antes que cualquier v2: la migracion arranca la secuencia despues del ultimo v1.
 */
public final class ShardedChainVerifier {

    /** Resultado: valido o el primer problema; las cabezas de cada cadena (v1 aparte) y la raiz Merkle de las 16. */
    public record Result(boolean valid, long journals, String v1Head, Map<Integer, String> heads, String root,
                         Optional<Long> firstBrokenSeq, String reason) {
    }

    private final ChainVerifier v1 = new ChainVerifier();
    private final Map<Integer, String> prev = new TreeMap<>();
    private final Map<Integer, Long> expectedChainSeq = new TreeMap<>();
    private String v1Head;
    private long count;
    private Long brokenSeq;
    private String reason;

    public void accept(PostedJournal pj) {
        if (reason != null) {
            return;
        }
        if (!pj.v2()) {
            if (v1Head != null) {
                fail(pj.seq(), "journal v1 despues de uno v2");
                return;
            }
            v1.accept(pj);
            count++;
            return;
        }
        if (v1Head == null) {
            ChainVerifier.Result r = v1.result();
            if (!r.valid()) {
                fail(r.firstBrokenSeq().orElse(pj.seq()), "v1: " + r.reason());
                return;
            }
            v1Head = r.headHash();
        }
        int c = pj.chain();
        if (c < 0 || c >= HashChain.CHAINS) {
            fail(pj.seq(), "cadena inexistente " + c);
            return;
        }
        String expectedPrev = prev.getOrDefault(c, v1Head);
        long expected = expectedChainSeq.getOrDefault(c, 1L);
        if (pj.chainSeq() != expected) {
            fail(pj.seq(), "chain_seq no contigua en la cadena " + c);
        } else if (!pj.prevHash().equals(expectedPrev)) {
            fail(pj.seq(), "prev_hash no coincide en la cadena " + c);
        } else if (!HashChain.nextV2(pj.prevHash(), c, pj.chainSeq(), pj.journal()).equals(pj.entryHash())) {
            fail(pj.seq(), "entry_hash no coincide con el contenido (cadena " + c + ")");
        } else {
            prev.put(c, pj.entryHash());
            expectedChainSeq.put(c, expected + 1);
            count++;
        }
    }

    /** Un journal no se pudo ni reconstruir (p. ej. desbalanceado). */
    public void markCorrupt(long seq, String why) {
        if (reason == null) {
            fail(seq, "journal corrupto: " + why);
        }
    }

    public Result result() {
        String head1 = v1Head;
        if (head1 == null) {
            // sin journals v2 (o la v1 ya fallo): la cabeza v1 es hasta donde verifico
            ChainVerifier.Result r = v1.result();
            if (reason == null && !r.valid()) {
                fail(r.firstBrokenSeq().orElse(0L), "v1: " + r.reason());
            }
            head1 = r.headHash();
        }
        Map<Integer, String> heads = new TreeMap<>();
        List<String> ordered = new ArrayList<>();
        for (int c = 0; c < HashChain.CHAINS; c++) {
            String h = prev.getOrDefault(c, head1);
            heads.put(c, h);
            ordered.add(h);
        }
        return new Result(reason == null, count, head1, Map.copyOf(heads), HashChain.merkleRoot(ordered),
                Optional.ofNullable(brokenSeq), reason == null ? "ok" : reason);
    }

    /**
     * Ademas de la consistencia interna, compara contra las cabezas guardadas: la de v1 y la de cada cadena v2 (las que
     * todavia no tienen journals guardan la cabeza v1).
     */
    public Result resultAgainst(String storedV1Head, Map<Integer, String> storedHeads) {
        Result r = result();
        if (!r.valid()) {
            return r;
        }
        if (!r.v1Head().equals(storedV1Head)) {
            return broken(r, "la cabeza v1 no coincide con la guardada");
        }
        for (var e : r.heads().entrySet()) {
            String stored = storedHeads.getOrDefault(e.getKey(), storedV1Head);
            if (!e.getValue().equals(stored)) {
                return broken(r, "la cabeza de la cadena " + e.getKey() + " no coincide con la guardada");
            }
        }
        return r;
    }

    private static Result broken(Result r, String why) {
        return new Result(false, r.journals(), r.v1Head(), r.heads(), r.root(), Optional.empty(), why);
    }

    private void fail(long seq, String why) {
        brokenSeq = seq;
        reason = why;
    }
}

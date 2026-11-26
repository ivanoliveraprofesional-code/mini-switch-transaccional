package dev.miniswitch.issuer.ledger;

import java.util.Optional;

/**
 * Recorre la cadena en orden de seq y recalcula cada hash. Detecta: journals modificados,
 * insertados, borrados o reordenados, y una cabeza distinta del ancla externa.
 */
public final class ChainVerifier {

    public record Result(boolean valid, long journals, String headHash, Optional<Long> firstBrokenSeq, String reason) {

        static Result ok(long n, String head) {
            return new Result(true, n, head, Optional.empty(), "ok");
        }

        static Result broken(long n, String head, long seq, String reason) {
            return new Result(false, n, head, Optional.of(seq), reason);
        }
    }

    private String expectedPrev = HashChain.GENESIS;
    private long expectedSeq = 1;

    /** Verificador desde el genesis. */
    public ChainVerifier() {
    }

    /**
     * Verificador incremental desde un ancla ya verificada (seq, entry_hash): el primer journal que se acepte tiene que
     * ser {@code anchorSeq + 1} y encadenar con {@code anchorHash}. Lo usa la conciliacion diaria.
     */
    public static ChainVerifier fromAnchor(long anchorSeq, String anchorHash) {
        ChainVerifier v = new ChainVerifier();
        v.expectedSeq = anchorSeq + 1;
        v.expectedPrev = anchorHash;
        return v;
    }
    private long count;
    private Result failure;

    /** Alimentar en orden de seq. */
    public void accept(PostedJournal pj) {
        if (failure != null) {
            return;
        }
        if (pj.seq() != expectedSeq) {
            failure = Result.broken(count, expectedPrev, expectedSeq, "seq no contigua");
        } else if (!pj.prevHash().equals(expectedPrev)) {
            failure = Result.broken(count, expectedPrev, pj.seq(), "prev_hash no coincide");
        } else {
            String recomputed = HashChain.next(pj.prevHash(), pj.seq(), pj.journal());
            if (!recomputed.equals(pj.entryHash())) {
                failure = Result.broken(count, expectedPrev, pj.seq(), "entry_hash no coincide con el contenido");
            } else {
                expectedPrev = pj.entryHash();
                expectedSeq++;
                count++;
            }
        }
    }

    /** Un journal no se pudo ni reconstruir (p. ej. desbalanceado): la cadena esta rota en ese seq. */
    public void markCorrupt(long seq, String reason) {
        if (failure == null) {
            failure = Result.broken(count, expectedPrev, seq, "journal corrupto: " + reason);
        }
    }

    public Result result() {
        return failure != null ? failure : Result.ok(count, expectedPrev);
    }

    /** Ademas de la consistencia interna, compara la cabeza contra el ancla externa. */
    public Result resultAgainstAnchor(String anchoredHead) {
        Result r = result();
        if (r.valid() && !r.headHash().equals(anchoredHead)) {
            return Result.broken(r.journals(), r.headHash(), r.journals(), "la cabeza no coincide con el ancla");
        }
        return r;
    }
}

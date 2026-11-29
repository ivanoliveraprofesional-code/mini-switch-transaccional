package dev.miniswitch.issuer.ledger;

/**
 * Journal ya encadenado. {@code seq} es el numero global (orden y lecturas por lotes). {@code chain} es la cadena
 * (ADR 0033): {@code null} = cadena v1 (global, congelada), 0..15 = cadena v2; {@code chainSeq} es su posicion en esa
 * cadena (en v1 coincide con {@code seq}).
 */
public record PostedJournal(Journal journal, long seq, String prevHash, String entryHash, Integer chain, long chainSeq) {

    /** Journal de la cadena v1. */
    public PostedJournal(Journal journal, long seq, String prevHash, String entryHash) {
        this(journal, seq, prevHash, entryHash, null, seq);
    }

    public boolean v2() {
        return chain != null;
    }
}

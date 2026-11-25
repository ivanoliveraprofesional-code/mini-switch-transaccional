package dev.miniswitch.issuer.ledger;

/** Journal ya encadenado: numero de secuencia global y hashes. */
public record PostedJournal(Journal journal, long seq, String prevHash, String entryHash) {
}

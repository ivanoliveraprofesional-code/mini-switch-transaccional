package dev.miniswitch.issuer.adapter.jdbc;

import dev.miniswitch.issuer.ledger.ChainVerifier;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.JournalKind;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.issuer.ledger.Posting;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Lectura del ledger para verificacion de la cadena y totales (usa una conexion de solo lectura). */
public class JdbcLedgerReader {

    private static final int PAGE = 500;

    private final JdbcClient jdbc;

    public JdbcLedgerReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Recorre todo el ledger en paginas por seq y verifica la cadena v1 y las 16 v2 (ADR 0033). */
    public dev.miniswitch.issuer.ledger.ShardedChainVerifier.Result verifyChain() {
        var verifier = new dev.miniswitch.issuer.ledger.ShardedChainVerifier();
        long after = 0;
        while (true) {
            List<PostedJournal> page;
            try {
                page = page(after);
            } catch (CorruptJournalException e) {
                verifier.markCorrupt(e.seq, e.getMessage());
                return verifier.result();
            }
            if (page.isEmpty()) {
                return verifier.resultAgainst(storedHead(), storedChainHeads());
            }
            page.forEach(verifier::accept);
            after = page.get(page.size() - 1).seq();
        }
    }

    private static final class CorruptJournalException extends RuntimeException {
        final long seq;

        CorruptJournalException(long seq, String message) {
            super(message);
            this.seq = seq;
        }
    }

    /** Cabezas guardadas de las cadenas v2 (ADR 0033). */
    public java.util.Map<Integer, String> storedChainHeads() {
        java.util.Map<Integer, String> heads = new java.util.TreeMap<>();
        jdbc.sql("SELECT chain, head_hash FROM ledger_chain_shard").query((rs, n) -> {
            heads.put(rs.getInt("chain"), rs.getString("head_hash"));
            return null;
        }).list();
        return heads;
    }

    /** Cabeza de la cadena v1 (congelada desde la V10). */
    public String storedHead() {
        return java.util.Objects.requireNonNull(jdbc.sql("SELECT head_hash FROM ledger_chain_head WHERE id = 1").query(String.class).single(), "consulta escalar sin valor");
    }

    /** Invariante 1: la suma de todos los asientos del ledger es cero. */
    public long totalSum() {
        return java.util.Objects.requireNonNull(jdbc.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry").query(Long.class).single(), "consulta escalar sin valor");
    }

    private List<PostedJournal> page(long afterSeq) {
        record Row(UUID id, long seq, String kind, String ref, java.time.LocalDate bd, java.time.Instant at,
                   String prev, String hash, Integer chain, long chainSeq) {
        }
        List<Row> rows = jdbc.sql("""
                        SELECT journal_id, seq, kind, reference, business_date, created_at, prev_hash, entry_hash,
                               chain, chain_seq
                          FROM ledger_journal WHERE seq > :after ORDER BY seq LIMIT :limit""")
                .param("after", afterSeq).param("limit", PAGE)
                .query((rs, n) -> new Row(rs.getObject("journal_id", UUID.class), rs.getLong("seq"),
                        rs.getString("kind"), rs.getString("reference"),
                        rs.getObject("business_date", java.time.LocalDate.class),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), rs.getString("prev_hash"),
                        rs.getString("entry_hash"), (Integer) rs.getObject("chain", Integer.class),
                        rs.getObject("chain_seq") == null ? rs.getLong("seq") : rs.getLong("chain_seq")))
                .list();
        List<PostedJournal> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            List<Posting> postings = jdbc.sql("""
                            SELECT account_id, amount_minor FROM ledger_entry
                             WHERE journal_id = :id ORDER BY line_no""")
                    .param("id", r.id())
                    .query((rs, n) -> new Posting(rs.getString("account_id"), rs.getLong("amount_minor")))
                    .list();
            Journal j;
            try {
                j = new Journal(r.id(), JournalKind.valueOf(r.kind()), r.ref(), r.bd(), r.at(), postings);
            } catch (IllegalArgumentException e) {
                // Journal desbalanceado o con datos invalidos en la base: es una manipulacion.
                throw new CorruptJournalException(r.seq(), e.getMessage());
            }
            out.add(new PostedJournal(j, r.seq(), r.prev(), r.hash(), r.chain(), r.chainSeq()));
        }
        return out;
    }
}

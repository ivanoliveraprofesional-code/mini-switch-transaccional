package dev.miniswitch.recon.adapter;

import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.JournalKind;
import dev.miniswitch.issuer.ledger.Posting;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Ports;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Ledger del emisor con el rol {@code recon_ro} (solo SELECT). La reconstruccion de journals es la misma que usa el
 * emisor; el hash se recalcula con {@code libs/ledger-core} (formato canonico v1), no se le cree al emisor.
 */
public class JdbcLedgerReader implements Ports.LedgerReader {

    private static final String HOLD_COLUMNS = """
            h.hold_id, h.account_id, h.amount_minor, h.business_date, h.rrn, h.terminal_id, h.stan, h.status,
            h.stand_in, j.seq AS capture_seq""";

    private final JdbcClient db;
    private final org.springframework.transaction.support.TransactionTemplate snapshot;

    public JdbcLedgerReader(JdbcClient db) {
        this.db = db;
        this.snapshot = null;
    }

    /** Con foto consistente: {@link #consistent} corre en una transaccion REPEATABLE READ de solo lectura. */
    public JdbcLedgerReader(javax.sql.DataSource ds) {
        this.db = JdbcClient.create(ds);
        var t = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        t.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        t.setReadOnly(true);
        this.snapshot = t;
    }

    @Override
    public <T> T consistent(java.util.function.Supplier<T> work) {
        return snapshot == null ? work.get() : snapshot.execute(s -> work.get());
    }

    @Override
    public List<LedgerHold> holdsOf(LocalDate day) {
        return db.sql("SELECT " + HOLD_COLUMNS + """
                         FROM hold h LEFT JOIN ledger_journal j ON j.journal_id = h.capture_journal_id
                        WHERE h.business_date = :d ORDER BY h.created_at, h.hold_id""")
                .param("d", day).query(JdbcLedgerReader::hold).list();
    }

    @Override
    public List<LedgerHold> capturedOn(LocalDate day) {
        return db.sql("SELECT " + HOLD_COLUMNS + """
                         FROM hold h JOIN ledger_journal j ON j.journal_id = h.capture_journal_id
                        WHERE j.kind = 'CAPTURE' AND j.business_date = :d ORDER BY j.seq""")
                .param("d", day).query(JdbcLedgerReader::hold).list();
    }

    @Override
    public List<PostedJournal> journalsAfter(long afterSeq, int max) {
        record Row(UUID id, long seq, String kind, String ref, LocalDate bd, Instant at, String prev, String hash,
                   Integer chain, long chainSeq) {
        }
        List<Row> rows = db.sql("""
                        SELECT journal_id, seq, kind, reference, business_date, created_at, prev_hash, entry_hash,
                               chain, chain_seq
                          FROM ledger_journal WHERE seq > :after ORDER BY seq LIMIT :max""")
                .param("after", afterSeq).param("max", max)
                .query((rs, n) -> new Row(rs.getObject("journal_id", UUID.class), rs.getLong("seq"),
                        rs.getString("kind"), rs.getString("reference"), rs.getObject("business_date", LocalDate.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getString("prev_hash"),
                        rs.getString("entry_hash"), (Integer) rs.getObject("chain", Integer.class),
                        rs.getObject("chain_seq") == null ? rs.getLong("seq") : rs.getLong("chain_seq")))
                .list();
        List<PostedJournal> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            List<Posting> postings = db.sql("""
                            SELECT account_id, amount_minor FROM ledger_entry WHERE journal_id = :id ORDER BY line_no""")
                    .param("id", r.id())
                    .query((rs, n) -> new Posting(rs.getString("account_id"), rs.getLong("amount_minor"))).list();
            try {
                out.add(new PostedJournal(new Journal(r.id(), JournalKind.valueOf(r.kind()), r.ref(), r.bd(), r.at(),
                        postings), r.seq(), r.prev(), r.hash(), r.chain(), r.chainSeq()));
            } catch (IllegalArgumentException e) {
                throw new Ports.CorruptLedgerException(r.seq(), e.getMessage());
            }
        }
        return out;
    }

    @Override
    public Optional<String> entryHashAt(long seq) {
        return db.sql("SELECT entry_hash FROM ledger_journal WHERE seq = :s").param("s", seq).query(String.class)
                .optional();
    }

    @Override
    public dev.miniswitch.recon.domain.Model.ChainHeads heads() {
        Anchor v1 = db.sql("SELECT seq, head_hash FROM ledger_chain_head WHERE id = 1")
                .query((rs, n) -> new Anchor(rs.getLong("seq"), rs.getString("head_hash"))).single();
        // seq global del journal cabeza de cada cadena (las vacias tienen la cabeza v1)
        java.util.Map<Integer, Anchor> chains = new java.util.TreeMap<>();
        db.sql("""
                        SELECT s.chain, s.head_hash, j.seq FROM ledger_chain_shard s
                          LEFT JOIN ledger_journal j ON j.chain = s.chain AND j.chain_seq = s.seq""")
                .query((rs, n) -> {
                    long seq = rs.getObject("seq") == null ? v1.seq() : rs.getLong("seq");
                    chains.put(rs.getInt("chain"), new Anchor(seq, rs.getString("head_hash")));
                    return null;
                }).list();
        return new dev.miniswitch.recon.domain.Model.ChainHeads(v1, chains);
    }

    private static LedgerHold hold(ResultSet rs, int n) throws SQLException {
        return new LedgerHold(rs.getObject("hold_id", UUID.class), rs.getString("account_id"),
                rs.getLong("amount_minor"), rs.getObject("business_date", LocalDate.class), rs.getString("rrn"),
                rs.getString("terminal_id"), rs.getString("stan"), rs.getString("status"), rs.getBoolean("stand_in"),
                rs.getObject("capture_seq", Long.class));
    }
}

package dev.miniswitch.issuer.adapter.jdbc;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.auth.IdempotencyKey;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.issuer.domain.CardAccount;
import dev.miniswitch.issuer.domain.Hold;
import dev.miniswitch.issuer.domain.IssuerStore;
import dev.miniswitch.issuer.domain.OutboxEvent;
import dev.miniswitch.issuer.ledger.HashChain;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.issuer.ledger.Posting;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Adaptador PostgreSQL del puerto {@link IssuerStore}. Isolation READ COMMITTED + locks explicitos. */
public class JdbcIssuerStore implements IssuerStore {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final java.util.function.Supplier<java.util.Map<String, String>> traceContext;

    public JdbcIssuerStore(JdbcClient jdbc, ObjectMapper json) {
        this(jdbc, json, java.util.Map::of);
    }

    /** {@code traceContext}: la traza en curso al encolar un evento (spec preparacion-m4, TraceContextCapture). */
    public JdbcIssuerStore(JdbcClient jdbc, ObjectMapper json,
                           java.util.function.Supplier<java.util.Map<String, String>> traceContext) {
        this.jdbc = jdbc;
        this.json = json;
        this.traceContext = traceContext;
    }

    @Override
    public ClaimResult claim(IdempotencyKey key, String fingerprint, String rrn) {
        int inserted = jdbc.sql("""
                        INSERT INTO processed_message (terminal_id, stan, local_date, mti_base, rrn, fingerprint)
                        VALUES (:t, :s, :d, :m, :rrn, :fp)
                        ON CONFLICT DO NOTHING""")
                .param("t", key.terminalId()).param("s", key.stan()).param("d", key.localDate())
                .param("m", key.mtiBase()).param("rrn", rrn).param("fp", fingerprint)
                .update();
        if (inserted == 1) {
            return new Claimed();
        }
        return jdbc.sql("""
                        SELECT fingerprint, response_code, authorization_id, rrn, stan, available_balance
                          FROM processed_message
                         WHERE terminal_id = :t AND stan = :s AND local_date = :d AND mti_base = :m""")
                .param("t", key.terminalId()).param("s", key.stan()).param("d", key.localDate())
                .param("m", key.mtiBase())
                .query((rs, n) -> {
                    String code = rs.getString("response_code");
                    if (code == null) {
                        // No deberia pasar: la reserva y la respuesta se comprometen en la misma transaccion.
                        throw new IllegalStateException("clave de idempotencia sin respuesta: " + key);
                    }
                    long bal = rs.getLong("available_balance");
                    Long balance = rs.wasNull() ? null : bal;
                    return new AlreadyProcessed(rs.getString("fingerprint"), new AuthorizationResponse(
                            ResponseCode.fromCode(code), rs.getString("authorization_id"),
                            rs.getString("rrn"), rs.getString("stan"), balance, false));
                })
                .single();
    }

    @Override
    public void complete(IdempotencyKey key, AuthorizationResponse r, UUID holdId) {
        int updated = jdbc.sql("""
                        UPDATE processed_message
                           SET response_code = :code, authorization_id = :auth, available_balance = :bal,
                               hold_id = :hold, completed_at = now()
                         WHERE terminal_id = :t AND stan = :s AND local_date = :d AND mti_base = :m
                           AND response_code IS NULL""")
                .param("code", r.responseCode().code()).param("auth", r.authorizationId())
                .param("bal", r.availableBalance()).param("hold", holdId)
                .param("t", key.terminalId()).param("s", key.stan()).param("d", key.localDate())
                .param("m", key.mtiBase())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("no se pudo completar la clave de idempotencia " + key);
        }
    }

    /**
     * Si la original no existe, la inserta ya completada con la respuesta de lapida (12). Si un 0200 con esa clave
     * esta en vuelo, el {@code INSERT ... ON CONFLICT} espera a que termine: si commitea se lee lo que guardo, si hace
     * rollback la lapida entra. En ningun caso quedan original y lapida a la vez.
     */
    @Override
    public OriginalLookup insertOriginalOrFind(IdempotencyKey originalKey, String fingerprint, String rrn,
                                          AuthorizationResponse tombstone) {
        int inserted = jdbc.sql("""
                        INSERT INTO processed_message (terminal_id, stan, local_date, mti_base, rrn, fingerprint,
                                                       response_code, authorization_id, completed_at)
                        VALUES (:t, :s, :d, :m, :rrn, :fp, :code, :auth, now())
                        ON CONFLICT DO NOTHING""")
                .param("t", originalKey.terminalId()).param("s", originalKey.stan())
                .param("d", originalKey.localDate()).param("m", originalKey.mtiBase())
                .param("rrn", rrn).param("fp", fingerprint).param("code", tombstone.responseCode().code())
                .param("auth", tombstone.authorizationId())
                .update();
        if (inserted == 1) {
            return new Inserted();
        }
        return jdbc.sql("""
                        SELECT fingerprint, response_code, hold_id FROM processed_message
                         WHERE terminal_id = :t AND stan = :s AND local_date = :d AND mti_base = :m""")
                .param("t", originalKey.terminalId()).param("s", originalKey.stan())
                .param("d", originalKey.localDate()).param("m", originalKey.mtiBase())
                .query((rs, n) -> new OriginalFound(rs.getString("fingerprint"),
                        ResponseCode.fromCode(rs.getString("response_code")),
                        Optional.ofNullable(rs.getObject("hold_id", UUID.class))))
                .single();
    }

    /** Mismo orden que una autorizacion: primero el lock de la cuenta, despues la fila del hold. */
    @Override
    public Optional<Hold> lockActiveHold(UUID holdId) {
        Optional<String> account = jdbc.sql("SELECT account_id FROM hold WHERE hold_id = :id")
                .param("id", holdId).query(String.class).optional();
        if (account.isEmpty()) {
            return Optional.empty();
        }
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:a, 0))").param("a", account.get())
                .query((rs, n) -> 1).single();
        return jdbc.sql("""
                        SELECT hold_id, account_id, amount_minor, business_date, rrn, terminal_id, stan, journal_id, stand_in,
                               created_at
                          FROM hold WHERE hold_id = :id AND status = 'ACTIVE' FOR UPDATE""")
                .param("id", holdId)
                .query((rs, n) -> new Hold(rs.getObject("hold_id", UUID.class), rs.getString("account_id"),
                        rs.getLong("amount_minor"), rs.getObject("business_date", LocalDate.class),
                        rs.getString("rrn"), rs.getString("terminal_id"), rs.getString("stan"),
                        rs.getObject("journal_id", UUID.class),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), rs.getBoolean("stand_in")))
                .optional();
    }

    @Override
    public Optional<String> holdStatus(UUID holdId) {
        return jdbc.sql("SELECT status FROM hold WHERE hold_id = :id").param("id", holdId).query(String.class)
                .optional();
    }

    @Override
    public Optional<UUID> holdIdOf(IdempotencyKey k) {
        return jdbc.sql("""
                        SELECT hold_id FROM processed_message
                         WHERE terminal_id = :t AND stan = :s AND local_date = :d AND mti_base = :m AND hold_id IS NOT NULL""")
                .param("t", k.terminalId()).param("s", k.stan()).param("d", k.localDate()).param("m", k.mtiBase())
                .query(UUID.class).optional();
    }

    @Override
    public java.util.List<Hold> activeHoldsUpTo(LocalDate businessDate, int max) {
        return jdbc.sql("""
                        SELECT hold_id, account_id, amount_minor, business_date, rrn, terminal_id, stan, journal_id,
                               stand_in, created_at
                          FROM hold WHERE status = 'ACTIVE' AND business_date <= :d
                         ORDER BY created_at, hold_id LIMIT :max""")
                .param("d", businessDate).param("max", max)
                .query((rs, n) -> new Hold(rs.getObject("hold_id", UUID.class), rs.getString("account_id"),
                        rs.getLong("amount_minor"), rs.getObject("business_date", LocalDate.class),
                        rs.getString("rrn"), rs.getString("terminal_id"), rs.getString("stan"),
                        rs.getObject("journal_id", UUID.class),
                        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant(), rs.getBoolean("stand_in")))
                .list();
    }

    @Override
    public long forcedExposure(String accountId) {
        return java.util.Objects.requireNonNull(jdbc.sql("""
                        SELECT coalesce(sum(amount_minor), 0) FROM hold
                         WHERE account_id = :a AND status = 'ACTIVE' AND stand_in""")
                .param("a", accountId).query(Long.class).single(), "consulta escalar sin valor");
    }

    @Override
    public void markHoldCaptured(UUID holdId, UUID captureJournalId) {
        int updated = jdbc.sql("""
                        UPDATE hold SET status = 'CAPTURED', capture_journal_id = :j
                         WHERE hold_id = :id AND status = 'ACTIVE'""")
                .param("j", captureJournalId).param("id", holdId).update();
        if (updated != 1) {
            throw new IllegalStateException("el hold " + holdId + " no estaba activo");
        }
    }

    @Override
    public long purgeProcessed(int retentionDays) {
        return java.util.Objects.requireNonNull(jdbc.sql("SELECT purge_processed_messages(:d)").param("d", retentionDays).query(Long.class).single(), "consulta escalar sin valor");
    }

    @Override
    public void markHoldReleased(UUID holdId) {
        int updated = jdbc.sql("UPDATE hold SET status = 'RELEASED' WHERE hold_id = :id AND status = 'ACTIVE'")
                .param("id", holdId).update();
        if (updated != 1) {
            throw new IllegalStateException("el hold " + holdId + " no estaba activo");
        }
    }

    /**
     * Lock por cuenta con un advisory lock transaccional: {@code SELECT ... FOR UPDATE} exigiria privilegio
     * UPDATE sobre {@code account}, que issuer_app no tiene (minimo privilegio, 7.5). El lock serializa las
     * autorizaciones de una misma cuenta y evita el write skew en saldo y limite diario (DDIA cap. 7).
     * Una colision de hash entre cuentas solo agrega serializacion, nunca rompe la correccion.
     */
    @Override
    public Optional<CardAccount> lockCardAccount(String panToken) {
        Optional<String> accountId = jdbc.sql("SELECT account_id FROM card WHERE pan_token = :token")
                .param("token", panToken).query(String.class).optional();
        if (accountId.isEmpty()) {
            return Optional.empty();
        }
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:a, 0))").param("a", accountId.get())
                .query((rs, n) -> 1).single();
        // Se relee despues del lock: lo que se decide es el estado vigente.
        return jdbc.sql("""
                        SELECT c.pan_token, c.status AS card_status, a.account_id, a.status AS account_status,
                               a.currency, a.daily_limit_minor, a.overdraft_minor,
                               p.pvv, p.pvki, p.failed_tries
                          FROM card c JOIN account a ON a.account_id = c.account_id
                          LEFT JOIN card_pin p ON p.pan_token = c.pan_token
                         WHERE c.pan_token = :token AND a.kind = 'CUSTOMER'""")
                .param("token", panToken)
                .query((rs, n) -> new CardAccount(
                        rs.getString("pan_token"), "ACTIVE".equals(rs.getString("card_status")),
                        rs.getString("account_id"), "ACTIVE".equals(rs.getString("account_status")),
                        rs.getString("currency"), rs.getLong("daily_limit_minor"), rs.getLong("overdraft_minor"),
                        rs.getString("pvv") == null ? Optional.empty()
                                : Optional.of(new dev.miniswitch.issuer.domain.PinReference(rs.getString("pvv"),
                                        rs.getInt("pvki"), rs.getInt("failed_tries")))))
                .optional();
    }

    @Override
    public void recordPinResult(String panToken, boolean success) {
        jdbc.sql("""
                        UPDATE card_pin SET failed_tries = CASE WHEN :ok THEN 0 ELSE failed_tries + 1 END
                         WHERE pan_token = :t""")
                .param("ok", success).param("t", panToken).update();
    }

    @Override
    public void reduceHold(UUID holdId, long newAmount) {
        int updated = jdbc.sql("""
                        UPDATE hold SET amount_minor = :v
                         WHERE hold_id = :id AND status = 'ACTIVE' AND amount_minor > :v AND :v > 0""")
                .param("v", newAmount).param("id", holdId).update();
        if (updated != 1) {
            throw new IllegalStateException("no se pudo reducir el hold " + holdId);
        }
    }

    @Override
    public void linkHold(IdempotencyKey key, UUID holdId) {
        int updated = jdbc.sql("""
                        UPDATE processed_message SET hold_id = :h
                         WHERE terminal_id = :t AND stan = :s AND local_date = :d AND mti_base = :m
                           AND hold_id IS NULL""")
                .param("h", holdId).param("t", key.terminalId()).param("s", key.stan())
                .param("d", key.localDate()).param("m", key.mtiBase()).update();
        if (updated != 1) {
            throw new IllegalStateException("no se pudo vincular el hold a " + key);
        }
    }

    @Override
    public long availableBalance(String accountId) {
        return java.util.Objects.requireNonNull(jdbc.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", accountId).query(Long.class).single(), "consulta escalar sin valor");
    }

    @Override
    public long usedToday(String accountId, LocalDate businessDate) {
        return java.util.Objects.requireNonNull(jdbc.sql("""
                        SELECT coalesce(sum(amount_minor), 0) FROM hold
                         WHERE account_id = :a AND business_date = :d AND status IN ('ACTIVE', 'CAPTURED')""")
                .param("a", accountId).param("d", businessDate).query(Long.class).single(), "consulta escalar sin valor");
    }

    @Override
    public PostedJournal append(Journal journal) {
        record Head(long seq, String hash) {
        }
        // ADR 0033: solo el lock de SU cadena (ultimo eslabon del orden de ADR 0021); el seq global sale de una
        // secuencia despues del lock, asi que dentro de una cadena crece con chain_seq.
        int chain = HashChain.chainOf(journal);
        Head head = java.util.Objects.requireNonNull(
                jdbc.sql("SELECT seq, head_hash FROM ledger_chain_shard WHERE chain = :c FOR UPDATE")
                        .param("c", chain)
                        .query((rs, n) -> new Head(rs.getLong("seq"), rs.getString("head_hash")))
                        .single(), "falta la cabeza de la cadena");
        long globalSeq = java.util.Objects.requireNonNull(
                jdbc.sql("SELECT nextval('ledger_seq')").query(Long.class).single(), "consulta escalar sin valor");
        PostedJournal posted = HashChain.linkV2(head.hash(), chain, head.seq(), globalSeq, journal);
        jdbc.sql("""
                        INSERT INTO ledger_journal (journal_id, seq, chain, chain_seq, kind, reference, business_date,
                                                    created_at, prev_hash, entry_hash)
                        VALUES (:id, :seq, :chain, :cseq, :kind, :ref, :bd, :at, :prev, :hash)""")
                .param("id", journal.journalId()).param("seq", posted.seq()).param("chain", chain)
                .param("cseq", posted.chainSeq()).param("kind", journal.kind().name())
                .param("ref", journal.reference()).param("bd", journal.businessDate())
                .param("at", java.time.OffsetDateTime.ofInstant(journal.createdAt(), java.time.ZoneOffset.UTC))
                .param("prev", posted.prevHash()).param("hash", posted.entryHash())
                .update();
        List<Posting> postings = journal.postings();
        for (int i = 0; i < postings.size(); i++) {
            jdbc.sql("""
                            INSERT INTO ledger_entry (journal_id, line_no, account_id, amount_minor)
                            VALUES (:id, :line, :acct, :amt)""")
                    .param("id", journal.journalId()).param("line", i + 1)
                    .param("acct", postings.get(i).accountId()).param("amt", postings.get(i).amount())
                    .update();
        }
        jdbc.sql("UPDATE ledger_chain_shard SET seq = :seq, head_hash = :hash WHERE chain = :c")
                .param("seq", posted.chainSeq()).param("hash", posted.entryHash()).param("c", chain).update();
        return posted;
    }

    @Override
    public void createHold(Hold h) {
        jdbc.sql("""
                        INSERT INTO hold (hold_id, account_id, amount_minor, business_date, rrn, terminal_id, stan,
                                          journal_id, created_at, stand_in)
                        VALUES (:id, :a, :amt, :bd, :rrn, :t, :s, :j, :at, :si)""")
                .param("si", h.standIn())
                .param("id", h.holdId()).param("a", h.accountId()).param("amt", h.amount())
                .param("bd", h.businessDate()).param("rrn", h.rrn()).param("t", h.terminalId())
                .param("s", h.stan()).param("j", h.journalId()).param("at", java.time.OffsetDateTime.ofInstant(h.createdAt(), java.time.ZoneOffset.UTC))
                .update();
    }

    @Override
    public Optional<dev.miniswitch.issuer.domain.PinReference> pinReference(String panToken) {
        return jdbc.sql("SELECT pvv, pvki, failed_tries FROM card_pin WHERE pan_token = :t").param("t", panToken)
                .query((rs, i) -> new dev.miniswitch.issuer.domain.PinReference(rs.getString("pvv"), rs.getInt("pvki"),
                        rs.getInt("failed_tries")))
                .optional();
    }

    @Override
    public void enqueue(OutboxEvent e) {
        try {
            jdbc.sql("""
                            INSERT INTO outbox_event (event_id, aggregate_id, event_type, payload, created_at,
                                                      trace_context)
                            VALUES (:id, :agg, :type, CAST(:payload AS jsonb), :at, CAST(:trace AS jsonb))""")
                    .param("id", e.eventId()).param("agg", e.aggregateId()).param("type", e.type())
                    .param("payload", json.writeValueAsString(e.payload()))
                    .param("trace", json.writeValueAsString(traceContext.get()))
                    .param("at", java.time.OffsetDateTime.ofInstant(e.createdAt(), java.time.ZoneOffset.UTC))
                    .update();
        } catch (JacksonException ex) {
            throw new IllegalStateException("evento no serializable", ex);
        }
    }
}

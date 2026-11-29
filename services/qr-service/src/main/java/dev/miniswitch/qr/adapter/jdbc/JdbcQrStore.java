package dev.miniswitch.qr.adapter.jdbc;

import dev.miniswitch.qr.domain.QrSession;
import dev.miniswitch.qr.domain.QrStateMachine.Event;
import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;
import dev.miniswitch.qr.domain.QrStore;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Postgres: cada transicion es un compare-and-set ({@code UPDATE ... WHERE state = :desde}). */
public class JdbcQrStore implements QrStore {

    private static final String COLUMNS = """
            id, kind, wallet_id, pan_token, amount_minor, currency, state, created_at, expires_at, terminal_id, stan,
            local_date, local_time, transmission_dt, rrn, authorization_id, counted_minor, verified_minor,
            response_code, dispensed_minor""";

    private final JdbcClient db;

    public JdbcQrStore(JdbcClient db) {
        this.db = db;
    }

    @Override
    public Optional<String> walletCard(String walletId) {
        return db.sql("SELECT pan_token FROM wallet_card WHERE wallet_id = :w").param("w", walletId)
                .query(String.class).optional();
    }

    @Override
    public void create(QrSession s) {
        db.sql("""
                        INSERT INTO qr_session (id, kind, wallet_id, pan_token, amount_minor, currency, state, created_at,
                                                expires_at, updated_at)
                        VALUES (:id, :kind, :wallet, :token, :amount, :currency, :state, :created, :expires, :created)""")
                .param("id", s.id()).param("kind", s.kind().name()).param("wallet", s.walletId())
                .param("token", s.panToken()).param("amount", s.amountMinor()).param("currency", s.currency())
                .param("state", s.state().name()).param("created", ts(s.createdAt()))
                .param("expires", ts(s.expiresAt())).update();
    }

    @Override
    public Optional<QrSession> find(UUID id) {
        return db.sql("SELECT " + COLUMNS + " FROM qr_session WHERE id = :id").param("id", id)
                .query(JdbcQrStore::map).optional();
    }

    @Override
    public String nextStan() {
        long n = java.util.Objects.requireNonNull(db.sql("SELECT nextval('qr_stan_seq')").query(Long.class).single(), "consulta escalar sin valor");
        return String.format("%06d", n);
    }

    @Override
    public boolean transition(QrSession u, State from, Event event, Instant now, Instant notExpiredAt) {
        int rows = db.sql("""
                        UPDATE qr_session SET state = :to, terminal_id = :terminal, stan = :stan, local_date = :date,
                               local_time = :time, transmission_dt = :tdt, rrn = :rrn, authorization_id = :auth,
                               counted_minor = :counted, verified_minor = :verified, response_code = :code,
                               dispensed_minor = :dispensed, updated_at = :now
                        WHERE id = :id AND state = :from
                          AND (CAST(:notExpired AS timestamptz) IS NULL OR expires_at > CAST(:notExpired AS timestamptz))""")
                .param("to", u.state().name()).param("terminal", u.terminalId()).param("stan", u.stan())
                .param("date", u.localDate()).param("time", u.localTime()).param("tdt", u.transmissionDateTime())
                .param("rrn", u.rrn()).param("auth", u.authorizationId()).param("counted", u.countedMinor())
                .param("verified", u.verifiedMinor()).param("code", u.responseCode())
                .param("dispensed", u.dispensedMinor()).param("now", ts(now))
                .param("id", u.id()).param("from", from.name())
                .param("notExpired", notExpiredAt == null ? null : ts(notExpiredAt)).update();
        if (rows == 1) {
            db.sql("""
                            INSERT INTO qr_session_event (session_id, from_state, to_state, event, at)
                            VALUES (:id, :from, :to, :event, :now)""")
                    .param("id", u.id()).param("from", from.name()).param("to", u.state().name())
                    .param("event", event.name()).param("now", ts(now)).update();
        }
        return rows == 1;
    }

    @Override
    public void enqueue(UUID sessionId, IssuerCommand.Type type, Instant now) {
        db.sql("""
                        INSERT INTO qr_issuer_command (id, session_id, type, status, next_attempt_at, created_at)
                        VALUES (:id, :session, :type, 'PENDING', :now, :now)
                        ON CONFLICT (session_id, type) DO NOTHING""")
                .param("id", UUID.randomUUID()).param("session", sessionId).param("type", type.name())
                .param("now", ts(now)).update();
    }

    @Override
    public List<IssuerCommand> leaseDue(Instant now, Instant leaseUntil, int max) {
        return db.sql("""
                        UPDATE qr_issuer_command SET attempts = attempts + 1, next_attempt_at = :lease
                        WHERE id IN (SELECT id FROM qr_issuer_command
                                     WHERE status = 'PENDING' AND next_attempt_at <= :now
                                     ORDER BY next_attempt_at LIMIT :max FOR UPDATE SKIP LOCKED)
                        RETURNING id, session_id, type, attempts""")
                .param("lease", ts(leaseUntil)).param("now", ts(now)).param("max", max)
                .query((rs, i) -> new IssuerCommand(rs.getObject("id", UUID.class),
                        rs.getObject("session_id", UUID.class), IssuerCommand.Type.valueOf(rs.getString("type")),
                        rs.getInt("attempts")))
                .list();
    }

    @Override
    public void markDone(UUID commandId, String responseCode, Instant now) {
        db.sql("UPDATE qr_issuer_command SET status = 'DONE', response_code = :code, done_at = :now WHERE id = :id")
                .param("code", responseCode).param("now", ts(now)).param("id", commandId).update();
    }

    @Override
    public void reschedule(UUID commandId, Instant nextAttempt) {
        db.sql("UPDATE qr_issuer_command SET next_attempt_at = :next WHERE id = :id AND status = 'PENDING'")
                .param("next", ts(nextAttempt)).param("id", commandId).update();
    }

    @Override
    public List<QrSession> expirable(Instant now, Instant scannedCutoff, int max) {
        return db.sql("SELECT " + COLUMNS + """
                         FROM qr_session
                        WHERE (state = 'CREATED' AND expires_at <= :now) OR (state = 'SCANNED' AND expires_at <= :cutoff)
                        ORDER BY expires_at LIMIT :max""")
                .param("now", ts(now)).param("cutoff", ts(scannedCutoff)).param("max", max)
                .query(JdbcQrStore::map).list();
    }

    @Override
    public List<QrSession> withPendingReversal(int max) {
        return db.sql("SELECT " + COLUMNS + """
                         FROM qr_session WHERE id IN (SELECT session_id FROM qr_issuer_command
                                                      WHERE type = 'REVERSE' AND status = 'PENDING')
                        ORDER BY created_at LIMIT :max""")
                .param("max", max).query(JdbcQrStore::map).list();
    }

    @Override
    public List<QrSession> inState(State state, int max) {
        return db.sql("SELECT " + COLUMNS + " FROM qr_session WHERE state = :s ORDER BY created_at LIMIT :max")
                .param("s", state.name()).param("max", max).query(JdbcQrStore::map).list();
    }

    private static QrSession map(ResultSet rs, int row) throws SQLException {
        return new QrSession(rs.getObject("id", UUID.class), Kind.valueOf(rs.getString("kind")),
                rs.getString("wallet_id"), rs.getString("pan_token"), rs.getLong("amount_minor"),
                rs.getString("currency"), State.valueOf(rs.getString("state")), instant(rs, "created_at"),
                instant(rs, "expires_at"), rs.getString("terminal_id"), rs.getString("stan"),
                rs.getString("local_date"), rs.getString("local_time"), rs.getString("transmission_dt"),
                rs.getString("rrn"), rs.getString("authorization_id"), rs.getObject("counted_minor", Long.class),
                rs.getObject("verified_minor", Long.class), rs.getString("response_code"),
                rs.getObject("dispensed_minor", Long.class));
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    /** Siempre UTC y en microsegundos (lo que guarda Postgres): asi el round-trip es exacto. */
    private static OffsetDateTime ts(Instant i) {
        return i.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }
}

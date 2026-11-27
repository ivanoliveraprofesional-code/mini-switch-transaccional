package dev.miniswitch.recon.adapter;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import dev.miniswitch.recon.domain.Ports;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Base propia de la conciliacion. */
public class JdbcReconStore implements Ports.ReconStore {

    private final JdbcClient db;
    private final ObjectMapper json;

    public JdbcReconStore(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Override
    public void saveEvent(UUID eventId, String type, String payloadJson) {
        JsonNode p;
        try {
            p = json.readTree(payloadJson);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("evento con JSON invalido");
        }
        UUID hold = p.hasNonNull("holdId") ? UUID.fromString(p.get("holdId").asText()) : null;
        LocalDate day = p.hasNonNull("businessDate") ? LocalDate.parse(p.get("businessDate").asText()) : null;
        db.sql("""
                        INSERT INTO event_store (event_id, event_type, hold_id, business_date, payload)
                        VALUES (:id, :type, :hold, :day, CAST(:payload AS jsonb)) ON CONFLICT (event_id) DO NOTHING""")
                .param("id", eventId).param("type", type).param("hold", hold).param("day", day)
                .param("payload", payloadJson).update();
    }

    @Override
    public List<HoldEvent> holdEventsOf(LocalDate day) {
        return db.sql("""
                        SELECT hold_id, payload->>'panToken' AS token, payload->>'authorizationId' AS auth, business_date
                          FROM event_store WHERE event_type = 'HoldPlaced' AND business_date = :d""")
                .param("d", day)
                .query((rs, n) -> new HoldEvent(rs.getObject("hold_id", UUID.class), rs.getString("token"),
                        rs.getString("auth"), rs.getObject("business_date", LocalDate.class)))
                .list();
    }

    @Override
    public Map<UUID, HoldEvent> holdEvents(Collection<UUID> holdIds) {
        Map<UUID, HoldEvent> out = new HashMap<>();
        if (holdIds.isEmpty()) {
            return out;
        }
        db.sql("""
                        SELECT hold_id, payload->>'panToken' AS token, payload->>'authorizationId' AS auth, business_date
                          FROM event_store WHERE event_type = 'HoldPlaced' AND hold_id IN (:ids)""")
                .param("ids", holdIds)
                .query((rs, n) -> new HoldEvent(rs.getObject("hold_id", UUID.class), rs.getString("token"),
                        rs.getString("auth"), rs.getObject("business_date", LocalDate.class)))
                .list().forEach(e -> out.put(e.holdId(), e));
        return out;
    }

    @Override
    public boolean saveReport(TerminalReport report) {
        String lines;
        try {
            lines = json.writeValueAsString(report.lines());
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
        int inserted = db.sql("""
                        INSERT INTO terminal_report (terminal_id, business_date, fingerprint, lines)
                        VALUES (:t, :d, :fp, CAST(:lines AS jsonb)) ON CONFLICT DO NOTHING""")
                .param("t", report.terminalId()).param("d", report.businessDate())
                .param("fp", report.fingerprint()).param("lines", lines).update();
        if (inserted == 1) {
            return true;
        }
        String stored = java.util.Objects.requireNonNull(db.sql("SELECT fingerprint FROM terminal_report WHERE terminal_id = :t AND business_date = :d")
                .param("t", report.terminalId()).param("d", report.businessDate()).query(String.class).single(), "consulta escalar sin valor");
        return stored.equals(report.fingerprint());
    }

    @Override
    public Map<String, TerminalReport> reportsOf(LocalDate day) {
        Map<String, TerminalReport> out = new HashMap<>();
        db.sql("SELECT terminal_id, lines::text AS lines FROM terminal_report WHERE business_date = :d").param("d", day)
                .query((rs, n) -> {
                    try {
                        List<TerminalReport.Line> lines = json.readValue(rs.getString("lines"), new TypeReference<>() {
                        });
                        return new TerminalReport(rs.getString("terminal_id"), day, lines);
                    } catch (JacksonException e) {
                        throw new IllegalStateException("reporte guardado ilegible", e);
                    }
                }).list().forEach(r -> out.put(r.terminalId(), r));
        return out;
    }

    @Override
    public List<Anchor> anchors() {
        return db.sql("SELECT seq, entry_hash FROM ledger_anchor ORDER BY seq")
                .query((rs, n) -> new Anchor(rs.getLong("seq"), rs.getString("entry_hash"))).list();
    }

    @Override
    public void saveAnchor(Anchor anchor, LocalDate day) {
        db.sql("""
                        INSERT INTO ledger_anchor (seq, entry_hash, business_date) VALUES (:s, :h, :d)
                        ON CONFLICT (seq) DO NOTHING""")
                .param("s", anchor.seq()).param("h", anchor.entryHash()).param("d", day).update();
    }

    @Override
    public void replaceExceptions(LocalDate day, List<ReconException> exceptions) {
        db.sql("DELETE FROM recon_exception WHERE business_date = :d").param("d", day).update();
        for (ReconException e : exceptions) {
            db.sql("""
                            INSERT INTO recon_exception (business_date, kind, cause, terminal_id, stan, rrn, amount_minor,
                                                         detail)
                            VALUES (:d, :k, :c, :t, :s, :r, :a, :det)""")
                    .param("d", day).param("k", e.kind()).param("c", e.cause()).param("t", e.terminalId())
                    .param("s", e.stan()).param("r", e.rrn()).param("a", e.amountMinor()).param("det", e.detail())
                    .update();
        }
    }

    @Override
    public List<ReconException> exceptionsOf(LocalDate day) {
        return db.sql("""
                        SELECT kind, cause, terminal_id, stan, rrn, amount_minor, detail FROM recon_exception
                         WHERE business_date = :d ORDER BY id""")
                .param("d", day)
                .query((rs, n) -> new ReconException(rs.getString("kind"), rs.getString("cause"),
                        rs.getString("terminal_id"), rs.getString("stan"), rs.getString("rrn"),
                        rs.getObject("amount_minor", Long.class), rs.getString("detail")))
                .list();
    }

    @Override
    public void saveRun(Ports.RunSummary r) {
        db.sql("""
                        INSERT INTO clearing_run (business_date, chain_valid, chain_reason, anchor_seq, anchor_hash,
                               captured, captured_minor, uncovered, uncovered_minor, file_name, file_sha256, file_lines,
                               file_total, exceptions, qr_decisions)
                        VALUES (:d, :valid, :reason, :seq, :hash, :cap, :capm, :unc, :uncm, :fn, :fsha, :fl, :ft, :ex, :qr)
                        ON CONFLICT (business_date) DO UPDATE SET chain_valid = EXCLUDED.chain_valid,
                               chain_reason = EXCLUDED.chain_reason, anchor_seq = EXCLUDED.anchor_seq,
                               anchor_hash = EXCLUDED.anchor_hash,
                               captured = clearing_run.captured + EXCLUDED.captured,
                               captured_minor = clearing_run.captured_minor + EXCLUDED.captured_minor,
                               uncovered = EXCLUDED.uncovered, uncovered_minor = EXCLUDED.uncovered_minor,
                               file_name = EXCLUDED.file_name, file_sha256 = EXCLUDED.file_sha256,
                               file_lines = EXCLUDED.file_lines, file_total = EXCLUDED.file_total,
                               exceptions = EXCLUDED.exceptions, qr_decisions = clearing_run.qr_decisions + EXCLUDED.qr_decisions,
                               finished_at = now()""")
                .param("d", r.businessDate()).param("valid", r.chainValid()).param("reason", r.chainReason())
                .param("seq", r.anchor().seq()).param("hash", r.anchor().entryHash())
                .param("cap", r.capture().captured()).param("capm", r.capture().capturedAmountMinor())
                .param("unc", r.capture().uncovered()).param("uncm", r.capture().uncoveredAmountMinor())
                .param("fn", r.fileName()).param("fsha", r.fileSha256()).param("fl", r.fileLines())
                .param("ft", r.fileTotalMinor()).param("ex", r.exceptions()).param("qr", r.qrDecisions()).update();
    }

    @Override
    public Optional<Ports.RunSummary> runOf(LocalDate day) {
        return db.sql("SELECT * FROM clearing_run WHERE business_date = :d").param("d", day)
                .query((rs, n) -> new Ports.RunSummary(day, rs.getBoolean("chain_valid"), rs.getString("chain_reason"),
                        new Anchor(rs.getLong("anchor_seq"), rs.getString("anchor_hash")),
                        new CaptureSummary(rs.getInt("captured"), rs.getLong("captured_minor"), rs.getInt("uncovered"),
                                rs.getLong("uncovered_minor"), 0),
                        rs.getString("file_name"), rs.getString("file_sha256"), rs.getInt("file_lines"),
                        rs.getLong("file_total"), rs.getInt("exceptions"), rs.getInt("qr_decisions")))
                .optional();
    }
}

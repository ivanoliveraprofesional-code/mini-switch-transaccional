package dev.miniswitch.invariants;

import dev.miniswitch.issuer.ledger.ShardedChainVerifier;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.recon.adapter.JdbcLedgerReader;
import dev.miniswitch.recon.domain.Ports;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Verificador de invariantes de dinero (spec M4, I1–I6). Solo lee: alcanza con el rol {@code recon_ro} del emisor (y
 * {@code recon_app} para la conciliacion). Devuelve las violaciones, no tira: el escenario decide y las muestra todas.
 */
public final class InvariantChecker {

    /** Una violacion: id del invariante (I1..I6) y detalle sin PAN ni token. */
    public record Violation(String invariant, String detail) {
        @Override
        public String toString() {
            return invariant + ": " + detail;
        }
    }

    /** Diferencias de dinero de la conciliacion (las que ponen una terminal en cuarentena, ADR 0030). */
    public static final Set<String> MONEY_EXCEPTIONS = Set.of("DEBITO_SIN_DISPENSADO", "DISPENSADO_SIN_DEBITO");

    private final JdbcClient issuer;
    private final JdbcLedgerReader ledger;

    /** {@code issuer}: la base del emisor; la cadena se verifica sobre una foto consistente (REPEATABLE READ). */
    public InvariantChecker(javax.sql.DataSource issuer) {
        this.issuer = JdbcClient.create(issuer);
        this.ledger = new JdbcLedgerReader(issuer);
    }

    /** I1, I2 e I3: todo lo que se puede verificar solo con el ledger del emisor. */
    public List<Violation> ledger() {
        List<Violation> out = new ArrayList<>();
        out.addAll(balanced());
        out.addAll(chain());
        out.addAll(noDoubleEffect());
        return out;
    }

    /** I1: el ledger suma 0. */
    public List<Violation> balanced() {
        long sum = java.util.Objects.requireNonNull(issuer.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry").query(Long.class).single(),
                "consulta escalar sin valor");
        return sum == 0 ? List.of() : List.of(new Violation("I1", "el ledger suma " + sum));
    }

    /**
     * I2: el ledger entero (cadena v1 desde el genesis y las 16 cadenas v2 desde su cabeza, ADR 0033) recalculado
     * coincide con las cabezas guardadas.
     */
    public List<Violation> chain() {
        return ledger.consistent(() -> chainNow(ledger));
    }

    private static List<Violation> chainNow(JdbcLedgerReader reader) {
        ShardedChainVerifier v = new ShardedChainVerifier();
        long after = 0;
        try {
            while (true) {
                List<PostedJournal> batch = reader.journalsAfter(after, 1_000);
                if (batch.isEmpty()) {
                    break;
                }
                batch.forEach(v::accept);
                after = batch.getLast().seq();
            }
        } catch (Ports.CorruptLedgerException e) {
            return List.of(new Violation("I2", e.getMessage()));
        }
        var heads = reader.heads();
        var r = v.resultAgainst(heads.v1().entryHash(), heads.hashes());
        return r.valid() ? List.of() : List.of(new Violation("I2", r.reason()));
    }

    /**
     * I3: sin doble efecto. (a) a lo sumo un hold vivo (activo o capturado) por operacion de terminal; (b) todo hold
     * tiene su journal; (c) lo retenido en SYS-HOLDS es exactamente la suma de los holds activos.
     */
    public List<Violation> noDoubleEffect() {
        List<Violation> out = new ArrayList<>();
        issuer.sql("""
                        SELECT terminal_id, stan, business_date, count(*) AS n FROM hold
                         WHERE status IN ('ACTIVE', 'CAPTURED')
                         GROUP BY terminal_id, stan, business_date, rrn HAVING count(*) > 1""")
                .query((rs, i) -> new Violation("I3", rs.getInt("n") + " holds vivos para " + rs.getString("terminal_id")
                        + "/" + rs.getString("stan") + " del " + rs.getDate("business_date")))
                .list().forEach(out::add);
        long sinJournal = java.util.Objects.requireNonNull(issuer.sql("""
                        SELECT count(*) FROM hold h LEFT JOIN ledger_journal j ON j.journal_id = h.journal_id
                         WHERE j.journal_id IS NULL""").query(Long.class).single(),
                "consulta escalar sin valor");
        if (sinJournal > 0) {
            out.add(new Violation("I3", sinJournal + " holds sin journal"));
        }
        long retenido = java.util.Objects.requireNonNull(issuer.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = 'SYS-HOLDS'")
                .query(Long.class).single(),
                "consulta escalar sin valor");
        long activos = java.util.Objects.requireNonNull(issuer.sql("SELECT coalesce(sum(amount_minor), 0) FROM hold WHERE status = 'ACTIVE'")
                .query(Long.class).single(),
                "consulta escalar sin valor");
        if (retenido != activos) {
            out.add(new Violation("I3", "SYS-HOLDS retiene " + retenido + " y los holds activos suman " + activos));
        }
        return out;
    }

    /**
     * I4: nada queda retenido de mas. Para cada RRN al que la terminal recibio 91 (resultado incierto, el gateway
     * reversa), una vez drenado el SAF no puede quedar un hold activo.
     */
    public List<Violation> noMoneyHeldAfter91(Collection<String> rrnsWith91) {
        if (rrnsWith91.isEmpty()) {
            return List.of();
        }
        return issuer.sql("SELECT rrn, amount_minor FROM hold WHERE status = 'ACTIVE' AND rrn IN (:rrns)")
                .param("rrns", List.copyOf(rrnsWith91))
                .query((rs, i) -> new Violation("I4", "rrn " + rs.getString("rrn") + " respondio 91 y retiene "
                        + rs.getLong("amount_minor")))
                .list();
    }

    /**
     * I4 en su forma fuerte, para los escenarios de caos: una vez drenado todo, los holds activos de la terminal son
     * exactamente los de las operaciones a las que se le respondio 00. Un hold de mas = dinero retenido por algo que
     * la terminal no dio por aprobado (91, sin respuesta); uno de menos = la terminal entrego dinero sin debito.
     */
    public List<Violation> activeHoldsMatch(String terminalId, Set<String> approvedRrns) {
        List<Violation> out = new ArrayList<>();
        Set<String> active = Set.copyOf(issuer.sql("SELECT rrn FROM hold WHERE status = 'ACTIVE' AND terminal_id = :t")
                .param("t", terminalId).query(String.class).list());
        active.stream().filter(r -> !approvedRrns.contains(r)).sorted()
                .forEach(r -> out.add(new Violation("I4", "hold activo de " + terminalId + " rrn " + r
                        + " que la terminal no recibio como aprobado")));
        approvedRrns.stream().filter(r -> !active.contains(r)).sorted()
                .forEach(r -> out.add(new Violation("I4", terminalId + " rrn " + r
                        + " se respondio 00 y no tiene hold activo")));
        return out;
    }

    /** I5: todo evento del outbox ya publicado llego a ledger.events ({@code consumed} = event-id leidos). */
    public List<Violation> outboxDelivered(Set<UUID> consumed) {
        List<Violation> out = new ArrayList<>();
        long pendientes = java.util.Objects.requireNonNull(issuer.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL")
                .query(Long.class).single(),
                "consulta escalar sin valor");
        if (pendientes > 0) {
            out.add(new Violation("I5", pendientes + " eventos del outbox sin publicar"));
        }
        List<UUID> publicados = issuer.sql("SELECT event_id FROM outbox_event WHERE published_at IS NOT NULL")
                .query(UUID.class).list();
        long perdidos = publicados.stream().filter(id -> !consumed.contains(id)).count();
        if (perdidos > 0) {
            out.add(new Violation("I5", perdidos + " eventos marcados publicados que no llegaron a ledger.events"));
        }
        return out;
    }

    /**
     * I6: la corrida de conciliacion del dia termino con la cadena valida y sin diferencias de dinero salvo las que el
     * escenario provoco a proposito ({@code expected}, por tipo).
     */
    public static List<Violation> reconciliation(JdbcClient recon, LocalDate day, Set<String> expected) {
        List<Violation> out = new ArrayList<>();
        List<Boolean> valid = recon.sql("SELECT chain_valid FROM clearing_run WHERE business_date = :d")
                .param("d", day).query(Boolean.class).list();
        if (valid.isEmpty()) {
            out.add(new Violation("I6", "no hubo corrida de conciliacion el " + day));
        } else if (!valid.getFirst()) {
            out.add(new Violation("I6", "la conciliacion del " + day + " encontro la cadena invalida"));
        }
        recon.sql("SELECT kind, count(*) AS n FROM recon_exception WHERE business_date = :d GROUP BY kind")
                .param("d", day)
                .query((rs, i) -> new Violation("I6", rs.getLong("n") + " excepciones " + rs.getString("kind")))
                .list().stream()
                .filter(v -> MONEY_EXCEPTIONS.stream().anyMatch(k -> v.detail().endsWith(" " + k))
                        && expected.stream().noneMatch(k -> v.detail().endsWith(" " + k)))
                .forEach(out::add);
        return out;
    }
}

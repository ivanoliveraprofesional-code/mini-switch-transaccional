package dev.miniswitch.invariants;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Verificador de invariantes por linea de comandos, para la etapa {@code carga} del pipeline (spec M4) contra el
 * Compose: I1–I3 sobre el ledger, I4 con los RRN que la carga vio con 91, I5 (outbox drenado) e I6 con el resultado
 * de la conciliacion del dia (JSON de {@code GET /internal/v1/clearing/{dia}}). Sale con 1 si hay alguna violacion.
 *
 * <pre>ISSUER_DB_URL=... ISSUER_DB_USER=... ISSUER_DB_PASSWORD=... java ... InvariantCheckerMain carga.json conciliacion.json</pre>
 */
public final class InvariantCheckerMain {

    private InvariantCheckerMain() {
    }

    public static void main(String[] args) throws Exception {
        List<InvariantChecker.Violation> violations = check(
                JdbcClient.create(new DriverManagerDataSource(System.getenv("ISSUER_DB_URL"),
                        System.getenv("ISSUER_DB_USER"), System.getenv("ISSUER_DB_PASSWORD"))),
                args.length > 0 ? Path.of(args[0]) : null, args.length > 1 ? Path.of(args[1]) : null);
        violations.forEach(v -> System.out.println("VIOLACION " + v));
        System.out.println(violations.isEmpty() ? "invariantes: I1-I6 ok" : "invariantes: " + violations.size()
                + " violaciones");
        if (!violations.isEmpty()) {
            System.exit(1);
        }
    }

    static List<InvariantChecker.Violation> check(JdbcClient issuer, Path loadReport, Path reconDay) throws Exception {
        ObjectMapper json = new ObjectMapper();
        InvariantChecker checker = new InvariantChecker(issuer);
        List<InvariantChecker.Violation> out = new ArrayList<>(checker.ledger());
        if (loadReport != null && Files.exists(loadReport)) {
            List<String> rrns = new ArrayList<>();
            json.readTree(loadReport.toFile()).path("resumen").path("rrnsWith91").forEach(n -> rrns.add(n.asString()));
            out.addAll(checker.noMoneyHeldAfter91(rrns));
        }
        long pending = issuer.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL").query(Long.class)
                .single();
        if (pending > 0) {
            out.add(new InvariantChecker.Violation("I5", pending + " eventos del outbox sin publicar"));
        }
        if (reconDay != null) {
            out.addAll(reconciliation(json.readTree(reconDay.toFile())));
        }
        return out;
    }

    /** I6 desde la API de la conciliacion: corrida con la cadena valida y sin diferencias de dinero. */
    static List<InvariantChecker.Violation> reconciliation(JsonNode day) {
        List<InvariantChecker.Violation> out = new ArrayList<>();
        if (day.isMissingNode() || day.path("run").isMissingNode()) {
            out.add(new InvariantChecker.Violation("I6", "no hubo corrida de conciliacion"));
            return out;
        }
        if (!day.path("run").path("chainValid").asBoolean(false)) {
            out.add(new InvariantChecker.Violation("I6", "la conciliacion encontro la cadena invalida"));
        }
        day.path("exceptions").forEach(e -> {
            String kind = e.path("kind").asString("");
            if (InvariantChecker.MONEY_EXCEPTIONS.contains(kind)) {
                out.add(new InvariantChecker.Violation("I6", "excepcion de dinero " + kind));
            }
        });
        return out;
    }
}

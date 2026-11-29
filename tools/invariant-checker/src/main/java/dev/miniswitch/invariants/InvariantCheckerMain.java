package dev.miniswitch.invariants;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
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
 * <pre>ISSUER_DB_URL=... ISSUER_DB_USER=... ISSUER_DB_PASSWORD=... java ... InvariantCheckerMain conciliacion.json carga.json [mas.json...]</pre>
 */
public final class InvariantCheckerMain {

    private InvariantCheckerMain() {
    }

    public static void main(String[] args) throws Exception {
        List<InvariantChecker.Violation> violations = check(
                singleConnection(System.getenv("ISSUER_DB_URL"),
                        System.getenv("ISSUER_DB_USER"), System.getenv("ISSUER_DB_PASSWORD")),
                args.length > 0 ? Path.of(args[0]) : null,
                java.util.Arrays.stream(args).skip(1).map(Path::of).toList());
        violations.forEach(v -> System.out.println("VIOLACION " + v));
        System.out.println(violations.isEmpty() ? "invariantes: I1-I6 ok" : "invariantes: " + violations.size()
                + " violaciones");
        if (!violations.isEmpty()) {
            System.exit(1);
        }
    }

    /** {@code loadReports}: los reportes de cada fase de la carga (los RRN con 91 de todas cuentan para I4). */
    static List<InvariantChecker.Violation> check(javax.sql.DataSource issuerDs, Path reconDay, List<Path> loadReports)
            throws Exception {
        JdbcClient issuer = JdbcClient.create(issuerDs);
        ObjectMapper json = new ObjectMapper();
        InvariantChecker checker = new InvariantChecker(issuerDs);
        List<InvariantChecker.Violation> out = new ArrayList<>(checker.ledger());
        List<String> rrns = new ArrayList<>();
        for (Path report : loadReports) {
            if (Files.exists(report)) {
                json.readTree(report.toFile()).path("resumen").path("rrnsWith91").forEach(n -> rrns.add(n.asString()));
            }
        }
        out.addAll(checker.noMoneyHeldAfter91(rrns));
        long pending = java.util.Objects.requireNonNull(issuer.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL").query(Long.class)
                .single(),
                "consulta escalar sin valor");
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

    /**
     * Una sola conexion reutilizada: el verificador hace una consulta por journal y, abriendo una conexion por consulta,
     * agoto los puertos efimeros de Windows con miles de journals ("Address already in use").
     */
    static SingleConnectionDataSource singleConnection(String url, String user, String password) {
        return new SingleConnectionDataSource(url, user, password, true);
    }
}

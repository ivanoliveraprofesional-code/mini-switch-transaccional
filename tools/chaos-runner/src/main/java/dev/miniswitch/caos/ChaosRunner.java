package dev.miniswitch.caos;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.invariants.InvariantChecker;
import dev.miniswitch.simulator.Terminal;
import dev.miniswitch.tls.TlsMaterial;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Escenarios de caos C1–C7 (spec M4, ADR 0031) contra el Compose de caos ({@code deploy/compose/caos.yaml}): fallas
 * inyectadas con Toxiproxy (API en 127.0.0.1:8474) y con {@code docker pause/stop/restart}; terminales por mTLS desde
 * el host; al final de cada escenario, el verificador de invariantes sobre la base del emisor. Cada escenario usa su
 * propia terminal CAOS000n y deja sanas las fallas. Sale con 1 si alguno fallo; reporte en JSON.
 *
 * <pre>ISSUER_DB_URL=... ISSUER_DB_USER=... ISSUER_DB_PASSWORD=... java ... ChaosRunner dir_pki salida.json</pre>
 */
public final class ChaosRunner {

    static final Pan PAN = Pan.of("4111111111111111");          // con PIN (demo)
    static final Pan PAN_SIN_PIN = Pan.of("4111110000000005");  // sin PVV (demo): compras sin PIN
    static final Pan PAN_NUEVA = Pan.of("4111112222222227");    // nunca tokenizada
    static final char[] PIN = "1234".toCharArray();
    static final String ARS = "032";
    static final ZoneId ZONA = ZoneId.of("America/Argentina/Buenos_Aires");
    static final String KAFKA = "mini-switch-kafka-1";
    static final String GATEWAY = "mini-switch-acquirer-gateway-1";
    static final String ISSUER = "mini-switch-issuer-authorizer-1";

    final Path pki;
    final JdbcClient db;
    final InvariantChecker checker;
    final ToxiproxyClient toxi = new ToxiproxyClient("127.0.0.1", 8474);
    final Proxy issuerGrpc;
    final Proxy issuerPostgres;
    final Proxy vault;
    final Proxy gatewayIso;
    int stan = (int) (System.currentTimeMillis() / 1000 % 500_000) + 1;

    ChaosRunner(Path pki, javax.sql.DataSource issuerDs) throws IOException {
        this.pki = pki;
        this.db = JdbcClient.create(issuerDs);
        this.checker = new InvariantChecker(issuerDs);
        this.issuerGrpc = toxi.getProxy("issuer-grpc");
        this.issuerPostgres = toxi.getProxy("issuer-postgres");
        this.vault = toxi.getProxy("vault");
        this.gatewayIso = toxi.getProxy("gateway-iso");
    }

    record Outcome(String scenario, boolean ok, List<String> codes, List<String> violations, String error) {
    }

    /** Lo que vio la terminal: RRN que recibieron 00 y los codigos en orden. */
    static final class Seen {
        final Set<String> approved = new HashSet<>();
        final List<String> codes = new ArrayList<>();

        Terminal.Result add(Terminal.Result r) {
            codes.add(r.responseCode());
            if ("00".equals(r.responseCode())) {
                approved.add(r.rrn());
            }
            return r;
        }

        void noAnswer() {
            codes.add("sin respuesta");
        }
    }

    interface Scenario {
        List<String> run(Seen seen) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Path pki = Path.of(args.length > 0 ? args[0] : "deploy/compose/pki");
        Path out = Path.of(args.length > 1 ? args[1] : "target/pipeline/caos.json");
        ChaosRunner r = new ChaosRunner(pki, singleConnection(System.getenv("ISSUER_DB_URL"),
                System.getenv("ISSUER_DB_USER"), System.getenv("ISSUER_DB_PASSWORD")));
        List<Outcome> outcomes = new ArrayList<>();
        outcomes.add(r.scenario("C1 emisor lento", r::c1));
        outcomes.add(r.scenario("C2 respuesta perdida", r::c2));
        outcomes.add(r.scenario("C5 vault caido", r::c5));
        outcomes.add(r.scenario("C6 base del emisor lenta y caida", r::c6));
        outcomes.add(r.scenario("C3 Kafka caido", r::c3));
        outcomes.add(r.scenario("C7 reinicio del gateway con SAF", r::c7));
        outcomes.add(r.scenario("C4 reinicio del emisor en la captura", r::c4)); // ultimo: captura todo el dia
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("escenarios", outcomes);
        Files.createDirectories(out.toAbsolutePath().getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
        outcomes.forEach(o -> System.out.printf("%s %s %s%s%n", o.ok() ? "OK   " : "FALLO", o.scenario(), o.codes(),
                o.ok() ? "" : " " + (o.error() != null ? o.error() : o.violations())));
        System.exit(outcomes.stream().allMatch(Outcome::ok) ? 0 : 1);
    }

    Outcome scenario(String name, Scenario s) {
        Seen seen = new Seen();
        try {
            heal();
            List<String> violations = s.run(seen);
            return new Outcome(name, violations.isEmpty(), seen.codes, violations, null);
        } catch (Exception | AssertionError e) {
            return new Outcome(name, false, seen.codes, List.of(), e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            try {
                heal();
                docker("unpause", KAFKA);
                docker("start", GATEWAY, ISSUER);
            } catch (Exception ignored) {
                // ya estaba sano
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ escenarios

    /**
     * C1: emisor lento (10 s) y despues caido. Lento: con PIN 91 + reverso; sin PIN, STIP, y como el emisor igual
     * proceso la original, el advice se ata a ella (un solo hold, ADR 0025). Caido: STIP y el advice crea el hold
     * forzado al volver. En ningun caso dos holds por operacion.
     */
    List<String> c1(Seen seen) throws Exception {
        String stipLento;
        String stipCaido;
        try (Terminal t = terminal("CAOS0001")) {
            issuerGrpc.toxics().latency("lento", ToxicDirection.DOWNSTREAM, 10_000);
            expect(seen.add(t.withdraw(PAN, PIN, 5_000, ARS)), "91");
            stipLento = expect(seen.add(t.purchaseWithoutPin(PAN_SIN_PIN, 10_000, ARS)), "00");
            heal();
            issuerGrpc.disable();
            stipCaido = expect(seen.add(t.purchaseWithoutPin(PAN_SIN_PIN, 5_000, ARS)), "00");
        }
        heal();
        List<String> v = holdsMatch("CAOS0001", seen);
        await(Duration.ofSeconds(90), () -> count("SELECT count(*) FROM processed_message WHERE terminal_id = 'CAOS0001'"
                + " AND mti_base = '0120'") == 2);
        for (String rrn : List.of(stipLento, stipCaido)) {
            if (count("SELECT count(*) FROM hold WHERE rrn = '" + rrn + "'") != 1) {
                v.add("C1: el STIP del rrn " + rrn + " no tiene exactamente un hold");
            }
        }
        if (count("SELECT count(*) FROM processed_message WHERE terminal_id = 'CAOS0001' AND mti_base = '0120'") != 2) {
            v.add("C1: los dos advices no llegaron al emisor");
        }
        if (count("SELECT count(*) FROM hold WHERE rrn = '" + stipCaido + "' AND stand_in") != 1) {
            v.add("C1: con el emisor caido el advice no creo el hold forzado");
        }
        return v;
    }

    /** C2: la respuesta se pierde entre gateway y terminal; reintento con el mismo STAN: la respuesta guardada. */
    List<String> c2(Seen seen) throws Exception {
        Clock fixed = Clock.fixed(Instant.now(), ZONA);
        int s = nextStan();
        gatewayIso.toxics().limitData("corte", ToxicDirection.DOWNSTREAM, 0);
        try (Terminal t = viaProxy("CAOS0002", s, fixed)) {
            t.withdraw(PAN, PIN, 3_000, ARS);
            seen.codes.add("respuesta recibida (no deberia)");
        } catch (IOException expected) {
            seen.noAnswer();
        }
        heal();
        try (Terminal t = viaProxy("CAOS0002", s, fixed)) {
            expect(seen.add(t.withdraw(PAN, PIN, 3_000, ARS)), "00");
        }
        List<String> v = holdsMatch("CAOS0002", seen);
        if (count("SELECT count(*) FROM hold WHERE terminal_id = 'CAOS0002'") != 1) {
            v.add("C2: el reintento genero un segundo hold");
        }
        return v;
    }

    /** C5: vault caido. Reciente sin PIN: cache; nueva: 96; con PIN: 96 (el PIN no se puede verificar). */
    List<String> c5(Seen seen) throws Exception {
        try (Terminal t = terminal("CAOS0005")) {
            expect(seen.add(t.purchaseWithoutPin(PAN_SIN_PIN, 1_000, ARS)), "00");
            vault.disable();
            expect(seen.add(t.purchaseWithoutPin(PAN_SIN_PIN, 1_000, ARS)), "00");
            expect(seen.add(t.purchaseWithoutPin(PAN_NUEVA, 1_000, ARS)), "96");
            expect(seen.add(t.withdraw(PAN, PIN, 1_000, ARS)), "96");
        }
        heal();
        return holdsMatch("CAOS0005", seen);
    }

    /** C6: Postgres del emisor lento (9 s) y despues caido: 91 + reverso, sin doble efecto al volver. */
    List<String> c6(Seen seen) throws Exception {
        try (Terminal t = terminal("CAOS0006")) {
            issuerPostgres.toxics().latency("pg-lento", ToxicDirection.DOWNSTREAM, 9_000);
            expect(seen.add(t.withdraw(PAN, PIN, 2_000, ARS)), "91");
            heal();
            issuerPostgres.disable();
            expect(seen.add(t.withdraw(PAN, PIN, 2_000, ARS)), "91");
        }
        heal();
        return holdsMatch("CAOS0006", seen);
    }

    /** C3: Kafka caido 30 s: nada aprobado de mas; al volver drenan el outbox y los reversos. */
    List<String> c3(Seen seen) throws Exception {
        try (Terminal t = terminal("CAOS0003")) {
            expect(seen.add(t.withdraw(PAN, PIN, 1_500, ARS)), "00");
            docker("pause", KAFKA);
            try {
                Terminal.Result r = seen.add(t.withdraw(PAN, PIN, 1_500, ARS));
                if (!Set.of("91", "96").contains(r.responseCode())) {
                    throw new AssertionError("con Kafka caido se esperaba 91 o 96 y llego " + r.responseCode());
                }
            } catch (IOException sinRespuesta) {
                seen.noAnswer();
            } finally {
                Thread.sleep(Duration.ofSeconds(5));
                docker("unpause", KAFKA);
            }
        }
        List<String> v = holdsMatch("CAOS0003", seen);
        await(Duration.ofSeconds(90), () -> count("SELECT count(*) FROM outbox_event WHERE published_at IS NULL") == 0);
        long pending = count("SELECT count(*) FROM outbox_event WHERE published_at IS NULL");
        if (pending > 0) {
            v.add("I5: " + pending + " eventos del outbox sin publicar despues de que volvio Kafka");
        }
        return v;
    }

    /** C7: el gateway se detiene con un reverso en su SAF durable; al volver lo recupera y lo entrega. */
    List<String> c7(Seen seen) throws Exception {
        long before = count("SELECT count(*) FROM processed_message WHERE terminal_id = 'CAOS0007' AND mti_base = '0420'");
        docker("pause", KAFKA);
        try (Terminal t = terminal("CAOS0007")) {
            try {
                seen.add(t.withdraw(PAN, PIN, 1_000, ARS));
            } catch (IOException sinRespuesta) {
                seen.noAnswer();
            }
        }
        Thread.sleep(Duration.ofSeconds(15)); // el gateway ya dio la original por incierta y guardo el 0420
        docker("stop", GATEWAY);
        docker("unpause", KAFKA);
        docker("start", GATEWAY);
        awaitHealthy(GATEWAY, Duration.ofMinutes(4));
        await(Duration.ofSeconds(90), () -> count("SELECT count(*) FROM processed_message WHERE terminal_id = 'CAOS0007'"
                + " AND mti_base = '0420'") > before);
        List<String> v = holdsMatch("CAOS0007", seen);
        if (count("SELECT count(*) FROM processed_message WHERE terminal_id = 'CAOS0007' AND mti_base = '0420'") <= before) {
            v.add("C7: el reverso del SAF no llego al emisor despues del reinicio");
        }
        return v;
    }

    /** C4: el emisor se reinicia en medio de la captura del clearing; la corrida repetida no captura dos veces. */
    List<String> c4(Seen seen) throws Exception {
        try (Terminal t = terminal("CAOS0004")) {
            for (int i = 0; i < 3; i++) {
                expect(seen.add(t.withdraw(PAN, PIN, 1_000, ARS)), "00");
            }
        }
        LocalDate today = LocalDate.now(ZONA);
        HttpClient ops = opsClient();
        issuerGrpc.toxics().latency("captura-lenta", ToxicDirection.DOWNSTREAM, 20_000);
        CompletableFuture<HttpResponse<String>> first = ops.sendAsync(run(today), HttpResponse.BodyHandlers.ofString());
        Thread.sleep(Duration.ofSeconds(3));
        docker("restart", ISSUER);
        heal();
        try {
            first.get(3, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException cortada) {
            // la corrida cortada puede fallar: lo que importa es la siguiente
        }
        awaitHealthy(ISSUER, Duration.ofMinutes(4));
        HttpResponse<String> again = ops.send(run(today), HttpResponse.BodyHandlers.ofString());
        List<String> v = new ArrayList<>();
        if (again.statusCode() != 200) {
            v.add("C4: la corrida repetida respondio " + again.statusCode());
        }
        HttpResponse<String> day = ops.send(HttpRequest.newBuilder(URI.create(recon("/internal/v1/clearing/" + today)))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        if (day.statusCode() == 404) {
            v.add("I6: no quedo ninguna corrida de conciliacion del dia");
        } else if (!new ObjectMapper().readTree(day.body()).path("run").path("chainValid").asBoolean(false)) {
            v.add("I6: la conciliacion encontro la cadena invalida");
        }
        if (count("SELECT count(*) FROM hold WHERE terminal_id = 'CAOS0004' AND status = 'CAPTURED'") != 3) {
            v.add("C4: los 3 holds del escenario no quedaron capturados una vez");
        }
        v.addAll(checker.ledger().stream().map(Object::toString).toList());
        return v;
    }

    // ------------------------------------------------------------------------------------------------ utilidades

    /** I1–I3 del ledger + I4 fuerte: los holds activos de la terminal son los de lo que recibio 00 (tras drenar). */
    List<String> holdsMatch(String terminal, Seen seen) {
        await(Duration.ofSeconds(90), () -> checker.activeHoldsMatch(terminal, seen.approved).isEmpty());
        List<String> v = new ArrayList<>(checker.ledger().stream().map(Object::toString).toList());
        v.addAll(checker.activeHoldsMatch(terminal, seen.approved).stream().map(Object::toString).toList());
        return v;
    }

    void heal() throws IOException {
        for (Proxy p : List.of(issuerGrpc, issuerPostgres, vault, gatewayIso)) {
            for (var t : p.toxics().getAll()) {
                t.remove();
            }
            p.enable();
        }
    }

    Terminal terminal(String id) throws IOException {
        return new Terminal(id, "localhost", 8583, 30_000, nextStan(), Clock.system(ZONA), tls(id));
    }

    Terminal viaProxy(String id, int stan, Clock clock) throws IOException {
        return new Terminal(id, "localhost", 18583, 20_000, stan, clock, tls(id));
    }

    int nextStan() {
        stan += 50;
        return stan;
    }

    SSLContext tls(String id) {
        Path dir = pki.resolve(id);
        return TlsMaterial.load(dir.resolve("cert.pem"), dir.resolve("key.pem"), pki.resolve("ca/services-ca.crt"), null)
                .sslContext(TlsMaterial.Trust.SERVICES);
    }

    HttpClient opsClient() {
        Path dir = pki.resolve("ops");
        SSLContext ctx = TlsMaterial.load(dir.resolve("cert.pem"), dir.resolve("key.pem"),
                pki.resolve("ca/services-ca.crt"), null).sslContext(TlsMaterial.Trust.SERVICES);
        return HttpClient.newBuilder().sslContext(ctx).connectTimeout(Duration.ofSeconds(10)).build();
    }

    static String recon(String path) {
        return "https://localhost:8093" + path;
    }

    static HttpRequest run(LocalDate day) {
        return HttpRequest.newBuilder(URI.create(recon("/internal/v1/clearing/" + day + "/run")))
                .timeout(Duration.ofMinutes(3)).POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    long count(String sql) {
        return java.util.Objects.requireNonNull(db.sql(sql).query(Long.class).single(),
                "consulta escalar sin valor");
    }

    /** Exige el codigo y devuelve el RRN. */
    static String expect(Terminal.Result r, String code) {
        if (!code.equals(r.responseCode())) {
            throw new AssertionError("se esperaba " + code + " y llego " + r.responseCode() + " (rrn " + r.rrn() + ")");
        }
        return r.rrn();
    }

    static void await(Duration max, BooleanSupplier cond) {
        long end = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < end) {
            try {
                if (cond.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException e) {
                // la base o el servicio todavia no vuelven: reintentar
            }
            sleep(Duration.ofSeconds(1));
        }
    }

    static void awaitHealthy(String container, Duration max) throws Exception {
        long end = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < end) {
            if (dockerOut("inspect", "-f", "{{.State.Health.Status}}", container).trim().equals("healthy")) {
                return;
            }
            sleep(Duration.ofSeconds(2));
        }
        throw new AssertionError(container + " no volvio a estar sano");
    }

    static void docker(String... args) throws Exception {
        dockerOut(args);
    }

    static String dockerOut(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("docker"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor(2, TimeUnit.MINUTES);
        return out;
    }

    static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Una sola conexion reutilizada: el verificador hace una consulta por journal y, abriendo una conexion por consulta,
     * agoto los puertos efimeros de Windows con miles de journals ("Address already in use").
     */
    static SingleConnectionDataSource singleConnection(String url, String user, String password) {
        return new SingleConnectionDataSource(url, user, password, true);
    }
}

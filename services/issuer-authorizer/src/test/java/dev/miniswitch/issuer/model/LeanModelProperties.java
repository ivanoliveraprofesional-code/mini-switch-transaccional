package dev.miniswitch.issuer.model;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.InMemoryIssuerStore;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.lifecycle.BeforeContainer;
import org.junit.jupiter.api.Assumptions;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests basados en modelo (ADR 0011): la implementacion Java y el modelo Lean ejecutable
 * ({@code formal/Main.lean}) reciben la misma secuencia de operaciones generada por jqwik y deben
 * producir exactamente las mismas respuestas, saldos disponibles, holds y suma del ledger.
 *
 * <p>El ejecutable se construye con {@code lake build} en {@code formal/}. Si no existe, el test se
 * omite, salvo que {@code -Dlean.model.required=true} (en CI siempre es obligatorio).
 */
class LeanModelProperties {

    static final long[] ACCOUNTS = {100, 101, 102};
    static final long UNKNOWN_ACCOUNT = 999;

    sealed interface Op permits Open, Fund, Auth, Rev, RevOfPrevious, AuthThenReverse {
    }

    record Open(long account, long limit) implements Op {
    }

    record Fund(long account, long amount) implements Op {
    }

    record Auth(int terminal, int stan, long account, long amount, boolean macValid) implements Op {
    }

    /** Reverso 0420 de la original (terminal, stan) con esos datos de negocio (M2). */
    record Rev(int terminal, int stan, long account, long amount, boolean macValid) implements Op {
    }

    /**
     * Reverso que copia exactamente un 0200 anterior (elegido por {@code pick}). Sin esto la huella casi nunca
     * coincidiria y no se ejercitaria la liberacion de holds. Se resuelve a {@link Rev} antes de ejecutar.
     */
    record RevOfPrevious(int pick, boolean macValid) implements Op {
    }

    /** 0200 con clave nueva (STAN 7..40) e importe chico, seguido de su reverso: ejercita la liberacion del hold. */
    record AuthThenReverse(int terminal, int stan, long account, long amount, boolean revMacValid) implements Op {
    }

    /** Reemplaza cada RevOfPrevious por un Rev concreto; si no hubo 0200 antes, reversa una original inexistente. */
    static List<Op> resolve(List<Op> ops) {
        List<Op> out = new ArrayList<>();
        List<Auth> seen = new ArrayList<>();
        for (Op op : ops) {
            if (op instanceof AuthThenReverse t) {
                Auth a = new Auth(t.terminal(), t.stan(), t.account(), t.amount(), true);
                seen.add(a);
                out.add(a);
                out.add(copy(a, t.revMacValid()));
            } else if (op instanceof Auth a) {
                seen.add(a);
                out.add(a);
            } else if (op instanceof RevOfPrevious r) {
                out.add(seen.isEmpty() ? new Rev(9, 999, 100, 1, r.macValid())
                        // casi siempre uno de los ultimos 0200 (lo que hace una terminal real tras un timeout)
                        : copy(seen.get(seen.size() - 1 - r.pick() % Math.min(seen.size(), r.pick() % 5 == 0 ? seen.size() : 2)), r.macValid()));
            } else {
                out.add(op);
            }
        }
        return out;
    }

    private static Rev copy(Auth a, boolean macValid) {
        return new Rev(a.terminal(), a.stan(), a.account(), a.amount(), macValid);
    }

    private static Path modelExe;

    @BeforeContainer
    static void locateModel() {
        String dir = System.getProperty("lean.model.dir", "../../formal/.lake/build/bin");
        Path exe = Path.of(dir, isWindows() ? "switch-model.exe" : "switch-model");
        boolean required = Boolean.getBoolean("lean.model.required");
        if (!Files.isExecutable(exe) && required) {
            throw new IllegalStateException("falta el modelo Lean: correr 'lake build' en formal/ (" + exe + ")");
        }
        modelExe = Files.isExecutable(exe) ? exe : null;
    }

    @Provide
    Arbitrary<List<Op>> scenarios() {
        Arbitrary<Long> account = Arbitraries.of(100L, 101L, 102L, 100L, 101L, UNKNOWN_ACCOUNT);
        Arbitrary<Op> fund = Combinators.combine(Arbitraries.of(100L, 101L, 102L),
                Arbitraries.longs().between(1, 40_000)).as(Fund::new);
        Arbitrary<Op> auth = Combinators.combine(
                Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(1, 6),        // pocos STAN: fuerza duplicados y colisiones
                account,
                Arbitraries.longs().between(0, 30_000).edgeCases(c -> c.includeOnly(0L, 30_000L)),
                Arbitraries.of(true, true, true, true, false)).as(Auth::new);
        Arbitrary<Op> rev = Combinators.combine(
                Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(1, 6),
                account,
                Arbitraries.longs().between(0, 30_000),
                Arbitraries.of(true, true, true, true, false)).as(Rev::new);
        Arbitrary<Op> revOfPrevious = Combinators.combine(Arbitraries.integers().between(0, 1_000),
                Arbitraries.of(true, true, true, true, false)).as(RevOfPrevious::new);
        Arbitrary<Op> authThenReverse = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(7, 40), Arbitraries.of(100L, 101L, 102L),
                Arbitraries.longs().between(1, 5_000), Arbitraries.of(true, true, true, false)).as(AuthThenReverse::new);
        Arbitrary<List<Op>> body = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(1, authThenReverse),
                net.jqwik.api.Tuple.of(2, fund), net.jqwik.api.Tuple.of(4, auth),
                net.jqwik.api.Tuple.of(1, rev), net.jqwik.api.Tuple.of(2, revOfPrevious)).list().ofMaxSize(50);
        Arbitrary<List<Op>> opens = Arbitraries.longs().between(0, 60_000).list().ofSize(ACCOUNTS.length)
                .map(limits -> {
                    List<Op> o = new ArrayList<>();
                    for (int i = 0; i < ACCOUNTS.length; i++) {
                        o.add(new Open(ACCOUNTS[i], limits.get(i)));
                    }
                    return o;
                });
        return Combinators.combine(opens, body).as((o, b) -> {
            List<Op> all = new ArrayList<>(o);
            all.addAll(b);
            return all;
        });
    }

    @Property(tries = 300)
    void javaYLeanProducenElMismoResultado(@ForAll("scenarios") List<Op> generated) throws Exception {
        Assumptions.assumeTrue(modelExe != null, "modelo Lean no compilado: se omite");
        List<Op> ops = resolve(generated);
        List<String> java = runJava(ops);
        List<String> lean = runLean(ops);
        assertThat(java).as("salida Java vs modelo Lean para %s", ops).isEqualTo(lean);
        // El generador tiene que ejercitar todos los caminos del reverso (si no, el test no prueba nada).
        net.jqwik.api.statistics.Statistics.label("efecto del reverso").coverage(c -> {
            for (var effect : dev.miniswitch.issuer.domain.AuthorizationEngine.ReversalEffect.values()) {
                c.check(effect).count((Integer n) -> n > 0);
            }
        });
    }

    // ---- Java: gateway (MAC) + issuer, con store en memoria ----

    private static List<String> runJava(List<Op> ops) {
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:00:00Z"), ZoneOffset.UTC);
        InMemoryIssuerStore store = new InMemoryIssuerStore();
        AuthorizationEngine engine = new AuthorizationEngine(store, store, clock, () -> "AUTH01");
        FundingService funding = new FundingService(store, store, clock);
        List<String> out = new ArrayList<>();
        List<Long> opened = new ArrayList<>();
        for (Op op : ops) {
            switch (op) {
                case Open o -> {
                    store.addCard(token(o.account()), accountId(o.account()), o.limit());
                    opened.add(o.account());
                    out.add("OK");
                }
                case Fund f -> {
                    funding.fund(accountId(f.account()), f.amount(), "fund");
                    out.add("OK");
                }
                case Auth a -> {
                    if (!a.macValid()) {
                        out.add(ResponseCode.SECURITY_VIOLATION.code()); // el gateway descarta, el emisor no se entera
                    } else {
                        AuthorizationRequest req = new AuthorizationRequest("0200", "011000",
                                new PanToken(token(a.account())), Money.of(a.amount(), "032"), "1125130000",
                                String.format("%06d", a.stan()), "100000", "1125",
                                String.format("RRN%09d", a.stan()), "TERM000" + a.terminal(), null, null);
                        out.add(engine.authorize(req).responseCode().code());
                    }
                }
                case Rev r -> {
                    if (!r.macValid()) {
                        out.add(ResponseCode.SECURITY_VIOLATION.code());
                    } else {
                        // El 0420 repite los campos del 0200 (mismo STAN, RRN, fecha y hora): spec M2.
                        AuthorizationRequest rev = new AuthorizationRequest("0420", "011000",
                                new PanToken(token(r.account())), Money.of(r.amount(), "032"), "1125130500",
                                String.format("%06d", r.stan()), "100000", "1125",
                                String.format("RRN%09d", r.stan()), "TERM000" + r.terminal(), null, null);
                        var result = engine.reverse(rev);
                        net.jqwik.api.statistics.Statistics.label("efecto del reverso").collect(result.effect());
                        out.add(result.response().responseCode().code());
                    }
                }
                case RevOfPrevious p -> throw new IllegalStateException("sin resolver: " + p);
                case AuthThenReverse t -> throw new IllegalStateException("sin resolver: " + t);
            }
        }
        for (long acc : opened) {
            out.add("BAL " + acc + " " + store.balanceOf(accountId(acc)) + " " + store.heldFor(accountId(acc)));
        }
        out.add("SUM " + store.totalSum());
        return out;
    }

    // ---- Lean: modelo ejecutable por stdin/stdout ----

    private static List<String> runLean(List<Op> ops) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(modelExe.toString()).redirectErrorStream(true).start();
        try (Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.US_ASCII)) {
            for (Op op : ops) {
                w.write(switch (op) {
                    case Open o -> "OPEN " + o.account() + " " + o.limit();
                    case Fund f -> "FUND " + f.account() + " " + f.amount();
                    // La huella del modelo es una funcion inyectiva de los campos que cambian en el generador.
                    case Auth a -> "AUTH " + a.terminal() + " " + a.stan() + " "
                            + (a.account() * 1_000_000 + a.amount()) + " " + a.account() + " " + a.amount()
                            + " " + (a.macValid() ? 1 : 0);
                    case Rev r -> "REV " + r.terminal() + " " + r.stan() + " "
                            + (r.account() * 1_000_000 + r.amount()) + " " + r.account() + " " + r.amount()
                            + " " + (r.macValid() ? 1 : 0);
                    case RevOfPrevious unresolved -> throw new IllegalStateException("sin resolver: " + unresolved);
                    case AuthThenReverse unresolved -> throw new IllegalStateException("sin resolver: " + unresolved);
                });
                w.write('\n');
            }
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = r.readLine()) != null) {
                out.add(line.trim());
            }
        }
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("el modelo Lean no termino");
        }
        return out;
    }

    static String accountId(long account) {
        return "ACC-" + account;
    }

    /** Token por cuenta: BIN de prueba + id, con digito final que NO pasa Luhn. */
    static String token(long account) {
        String body = "411111000000" + String.format("%03d", account);
        char check = Luhn.checkDigit(body);
        return body + (char) ('0' + (check - '0' + 1) % 10);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }
}

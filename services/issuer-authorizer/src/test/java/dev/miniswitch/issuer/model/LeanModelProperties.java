package dev.miniswitch.issuer.model;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.InMemoryIssuerStore;
import dev.miniswitch.issuer.domain.PinVerification;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.statistics.Statistics;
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
 * producir exactamente las mismas respuestas, saldos disponibles, holds, intentos de PIN y suma del ledger.
 *
 * <p>Cubre autorizacion con PIN (55/75), reversos totales y parciales (campo 95), reverso antes que la original y
 * advices de STIP (hold forzado, original tardia). El test exige que cada corrida ejercite todos esos caminos.
 *
 * <p>El ejecutable se construye con {@code lake build} en {@code formal/}. Si no existe, el test se
 * omite, salvo que {@code -Dlean.model.required=true} (en CI siempre es obligatorio).
 */
class LeanModelProperties {

    static final long[] ACCOUNTS = {100, 101, 102};
    static final long UNKNOWN_ACCOUNT = 999;
    /** PIN block "correcto" / "incorrecto" para la verificacion simulada (la real se prueba en vault y E2E). */
    static final String PIN_OK = "00000000000000AA";
    static final String PIN_BAD = "00000000000000BB";

    sealed interface Op permits Open, Fund, Auth, Rev, Adv, RevOfPrevious, AdvOfPrevious, AuthThenReverse,
            AdviceBeforeOriginal, ReverseBeforeOriginal, PinAttack, Credit, Cap, CapOfPrevious, AuthThenCapture {
    }

    /** Fondeo + 0200 + captura (a veces dos veces, a veces seguida de un reverso tardio). */
    record AuthThenCapture(int terminal, int stan, long account, long amount, boolean twice, boolean thenReverse)
            implements Op {
    }

    /** Clearing (M5): captura del hold de la original (terminal, stan). */
    record Cap(int terminal, int stan) implements Op {
    }

    /** Captura de un 0200 anterior. */
    record CapOfPrevious(int pick) implements Op {
    }

    /** Credito 0220 de un deposito QR verificado (M3). */
    record Credit(int terminal, int stan, long account, long amount) implements Op {
    }

    record Open(long account, long limit, boolean pin) implements Op {
    }

    record Fund(long account, long amount) implements Op {
    }

    record Auth(int terminal, int stan, long account, long amount, boolean macValid, boolean pinOk) implements Op {
    }

    /** Reverso 0420 de la original (terminal, stan); {@code keep} = importe dispensado (campo 95, 0 = total). */
    record Rev(int terminal, int stan, long account, long amount, boolean macValid, long keep) implements Op {
    }

    /** Advice 0120 de STIP de la original (terminal, stan). */
    record Adv(int terminal, int stan, long account, long amount) implements Op {
    }

    /** Reverso que copia un 0200 anterior (si no, la huella casi nunca coincidiria). */
    record RevOfPrevious(int pick, boolean macValid, int keepPercent) implements Op {
    }

    /** Advice que copia un 0200 anterior (STIP de una original que el emisor si vio). */
    record AdvOfPrevious(int pick) implements Op {
    }

    /** 0200 con clave nueva e importe chico, seguido de su reverso (total o parcial): ejercita la liberacion. */
    record AuthThenReverse(int terminal, int stan, long account, long amount, boolean revMacValid, int keepPercent)
            implements Op {
    }

    /** Advice de STIP con clave nueva seguido del 0200 tardio: ejercita hold forzado y "sin doble debito". */
    record AdviceBeforeOriginal(int terminal, int stan, long account, long amount) implements Op {
    }

    /** Reverso con clave nueva seguido del 0200 tardio: ejercita la lapida y el 12 (teorema 3). */
    record ReverseBeforeOriginal(int terminal, int stan, long account, long amount) implements Op {
    }

    /** Tres PIN incorrectos con claves distintas y uno correcto sobre la cuenta 102 (siempre con PIN): 55, 55, 75, 75. */
    record PinAttack(int terminal, int firstStan, long amount) implements Op {
    }

    static long keepFor(long amount, int keepPercent) {
        return keepPercent <= 0 ? 0 : amount * keepPercent / 100;
    }

    /** Reemplaza las operaciones compuestas por operaciones concretas (lo que reciben Java y Lean). */
    static List<Op> resolve(List<Op> ops) {
        List<Op> out = new ArrayList<>();
        List<Auth> seen = new ArrayList<>();
        for (Op op : ops) {
            switch (op) {
                case AuthThenReverse t -> {
                    Auth a = new Auth(t.terminal(), t.stan(), t.account(), t.amount(), true, true);
                    seen.add(a);
                    out.add(a);
                    out.add(new Rev(a.terminal(), a.stan(), a.account(), a.amount(), t.revMacValid(),
                            keepFor(a.amount(), t.keepPercent())));
                }
                case AdviceBeforeOriginal b -> {
                    out.add(new Adv(b.terminal(), b.stan(), b.account(), b.amount()));
                    Auth late = new Auth(b.terminal(), b.stan(), b.account(), b.amount(), true, true);
                    seen.add(late);
                    out.add(late);
                }
                case ReverseBeforeOriginal b -> {
                    out.add(new Rev(b.terminal(), b.stan(), b.account(), b.amount(), true, 0));
                    Auth late = new Auth(b.terminal(), b.stan(), b.account(), b.amount(), true, true);
                    seen.add(late);
                    out.add(late);
                }
                case PinAttack p -> {
                    for (int i = 0; i < 4; i++) {
                        Auth a = new Auth(p.terminal(), p.firstStan() + i, 102, p.amount(), true, i == 3);
                        seen.add(a);
                        out.add(a);
                    }
                }
                case Auth a -> {
                    seen.add(a);
                    out.add(a);
                }
                case RevOfPrevious r -> {
                    if (seen.isEmpty()) {
                        out.add(new Rev(9, 999, 100, 1, r.macValid(), 0));
                    } else {
                        Auth a = seen.get(seen.size() - 1 - r.pick() % Math.min(seen.size(), 3));
                        out.add(new Rev(a.terminal(), a.stan(), a.account(), a.amount(), r.macValid(),
                                keepFor(a.amount(), r.keepPercent())));
                    }
                }
                case AuthThenCapture t -> {
                    out.add(new Fund(t.account(), t.amount()));
                    Auth a = new Auth(t.terminal(), t.stan(), t.account(), t.amount(), true, true);
                    seen.add(a);
                    out.add(a);
                    out.add(new Cap(t.terminal(), t.stan()));
                    if (t.twice()) {
                        out.add(new Cap(t.terminal(), t.stan()));
                    }
                    if (t.thenReverse()) {
                        out.add(new Rev(a.terminal(), a.stan(), a.account(), a.amount(), true, 0));
                    }
                }
                case CapOfPrevious c -> {
                    if (seen.isEmpty()) {
                        out.add(new Cap(9, 999));
                    } else {
                        Auth a = seen.get(seen.size() - 1 - c.pick() % Math.min(seen.size(), 3));
                        out.add(new Cap(a.terminal(), a.stan()));
                    }
                }
                case AdvOfPrevious p -> {
                    if (!seen.isEmpty()) {
                        Auth a = seen.get(seen.size() - 1 - p.pick() % Math.min(seen.size(), 3));
                        out.add(new Adv(a.terminal(), a.stan(), a.account(), a.amount()));
                    }
                }
                default -> out.add(op);
            }
        }
        return out;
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
        Arbitrary<Long> known = Arbitraries.of(100L, 101L, 102L);
        Arbitrary<Boolean> mac = Arbitraries.of(true, true, true, true, false);
        Arbitrary<Integer> keepPercent = Arbitraries.of(0, 0, 0, 25, 50, 99);
        Arbitrary<Op> fund = Combinators.combine(known, Arbitraries.longs().between(1, 40_000)).as(Fund::new);
        Arbitrary<Op> auth = Combinators.combine(
                Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(1, 6),        // pocos STAN: fuerza duplicados y colisiones
                account,
                Arbitraries.longs().between(0, 30_000).edgeCases(c -> c.includeOnly(0L, 30_000L)),
                mac,
                Arbitraries.of(true, true, true, false)).as(Auth::new);
        Arbitrary<Op> rev = Combinators.combine(
                Arbitraries.integers().between(1, 2), Arbitraries.integers().between(1, 6), account,
                Arbitraries.longs().between(0, 30_000), mac, Arbitraries.longs().between(0, 5_000))
                .as(Rev::new);
        Arbitrary<Op> revOfPrevious = Combinators.combine(Arbitraries.integers().between(0, 1_000), mac, keepPercent)
                .as(RevOfPrevious::new);
        Arbitrary<Op> advOfPrevious = Arbitraries.integers().between(0, 1_000).map(AdvOfPrevious::new);
        Arbitrary<Op> authThenReverse = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(7, 40), known, Arbitraries.longs().between(1, 5_000),
                Arbitraries.of(true, true, true, false), keepPercent).as(AuthThenReverse::new);
        Arbitrary<Op> adviceFirst = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(41, 60), account, Arbitraries.longs().between(1, 50_000))
                .as(AdviceBeforeOriginal::new);
        Arbitrary<Op> reverseFirst = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(61, 80), account, Arbitraries.longs().between(1, 20_000))
                .as(ReverseBeforeOriginal::new);
        Arbitrary<Op> pinAttack = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(81, 96), Arbitraries.longs().between(1, 5_000)).as(PinAttack::new);
        Arbitrary<Op> credit = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(1, 4), account,
                Arbitraries.longs().between(0, 20_000).edgeCases(c -> c.includeOnly(0L))).as(Credit::new);
        Arbitrary<Op> authThenCapture = Combinators.combine(Arbitraries.integers().between(1, 2),
                Arbitraries.integers().between(100, 140), known, Arbitraries.longs().between(1, 3_000),
                Arbitraries.of(true, false), Arbitraries.of(true, false)).as(AuthThenCapture::new);
        Arbitrary<Op> capOfPrevious = Arbitraries.integers().between(0, 1_000).map(CapOfPrevious::new);
        Arbitrary<List<Op>> body = Arbitraries.frequencyOf(
                Tuple.of(2, capOfPrevious),
                Tuple.of(1, authThenCapture),
                Tuple.of(1, credit),
                Tuple.of(1, reverseFirst), Tuple.of(1, pinAttack),
                Tuple.of(2, fund), Tuple.of(4, auth), Tuple.of(1, rev), Tuple.of(2, revOfPrevious),
                Tuple.of(1, advOfPrevious), Tuple.of(1, authThenReverse), Tuple.of(1, adviceFirst))
                .list().ofMaxSize(50);
        Arbitrary<List<Op>> opens = Combinators.combine(
                        Arbitraries.longs().between(0, 60_000).list().ofSize(ACCOUNTS.length),
                        Arbitraries.of(true, false).list().ofSize(ACCOUNTS.length))
                .as((limits, pins) -> {
                    List<Op> o = new ArrayList<>();
                    for (int i = 0; i < ACCOUNTS.length; i++) {
                        o.add(new Open(ACCOUNTS[i], limits.get(i), ACCOUNTS[i] == 102 || pins.get(i)));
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
        // Cada corrida tiene que ejercitar todos los caminos (si no, el test no prueba nada).
        Statistics.label("efecto del reverso").coverage(c -> {
            for (var e : AuthorizationEngine.ReversalEffect.values()) {
                c.check(e).count((Integer n) -> n > 0);
            }
        });
        Statistics.label("efecto del advice").coverage(c -> {
            c.check(AuthorizationEngine.AdviceEffect.FORCED_HOLD).count((Integer n) -> n > 0);
            c.check(AuthorizationEngine.AdviceEffect.ALREADY_DECIDED).count((Integer n) -> n > 0);
            c.check(AuthorizationEngine.AdviceEffect.DUPLICATE).count((Integer n) -> n > 0);
        });
        Statistics.label("efecto de la captura").coverage(c -> {
            c.check(AuthorizationEngine.CaptureEffect.CAPTURED).count((Integer n) -> n > 0);
            c.check(AuthorizationEngine.CaptureEffect.ALREADY_CAPTURED).count((Integer n) -> n > 0);
            c.check(AuthorizationEngine.CaptureEffect.NOT_FOUND).count((Integer n) -> n > 0);
            c.check(AuthorizationEngine.CaptureEffect.UNCOVERED).count((Integer n) -> n > 0);
        });
        Statistics.label("respuesta del credito").coverage(c -> {
            for (String code : List.of("00", "13", "14", "94")) {
                c.check(code).count((Integer n) -> n > 0);
            }
        });
        Statistics.label("respuesta del 0200").coverage(c -> {
            for (String code : List.of("00", "12", "14", "51", "55", "61", "75", "94")) {
                c.check(code).count((Integer n) -> n > 0);
            }
        });
    }

    // ---- Java: gateway (MAC) + issuer, con store en memoria ----

    private static AuthorizationRequest request(String mti, int terminal, int stan, long account, long amount,
                                                String pinBlock) {
        String processingCode = mti.equals("0220") ? "210000" : "011000";
        return new AuthorizationRequest(mti, processingCode, new PanToken(token(account)), Money.of(amount, "032"),
                "1125130000", String.format("%06d", stan), "100000", "1125", String.format("RRN%09d", stan),
                "TERM000" + terminal, null, pinBlock);
    }

    private static List<String> runJava(List<Op> ops) {
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:00:00Z"), ZoneOffset.UTC);
        InMemoryIssuerStore store = new InMemoryIssuerStore();
        PinVerification pins = (token, block, pvv, pvki) ->
                PIN_OK.equals(block) ? PinVerification.Result.MATCH : PinVerification.Result.MISMATCH;
        AuthorizationEngine engine = new AuthorizationEngine(store, store, clock, () -> "AUTH01", pins);
        FundingService funding = new FundingService(store, store, clock);
        List<String> out = new ArrayList<>();
        List<Long> opened = new ArrayList<>();
        for (Op op : ops) {
            switch (op) {
                case Open o -> {
                    if (o.pin()) {
                        store.addCardWithPin(token(o.account()), accountId(o.account()), o.limit(), "1234");
                    } else {
                        store.addCard(token(o.account()), accountId(o.account()), o.limit());
                    }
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
                        String code = engine.authorize(request("0200", a.terminal(), a.stan(), a.account(),
                                a.amount(), a.pinOk() ? PIN_OK : PIN_BAD)).responseCode().code();
                        Statistics.label("respuesta del 0200").collect(code);
                        out.add(code);
                    }
                }
                case Rev r -> {
                    if (!r.macValid()) {
                        out.add(ResponseCode.SECURITY_VIOLATION.code());
                    } else {
                        // El 0420 repite los campos del 0200 (mismo STAN, RRN, fecha y hora): spec M2.
                        AuthorizationRequest rev = request("0420", r.terminal(), r.stan(), r.account(), r.amount(),
                                null);
                        if (r.keep() > 0) {
                            rev = rev.withReplacementAmount(r.keep());
                        }
                        var result = engine.reverse(rev);
                        Statistics.label("efecto del reverso").collect(result.effect());
                        out.add(result.response().responseCode().code());
                    }
                }
                case Adv a -> {
                    var result = engine.advise(request("0200", a.terminal(), a.stan(), a.account(), a.amount(), null),
                            "STIP01");
                    Statistics.label("efecto del advice").collect(result.effect());
                    out.add(result.response().responseCode().code());
                }
                case Cap c -> {
                    var result = engine.capture(new dev.miniswitch.common.auth.IdempotencyKey("TERM000" + c.terminal(),
                            String.format("%06d", c.stan()), "1125", "0200"), java.time.LocalDate.now(clock));
                    Statistics.label("efecto de la captura").collect(result.effect());
                    out.add(result.code().code());
                }
                case Credit c -> {
                    String code = engine.credit(request("0220", c.terminal(), c.stan(), c.account(), c.amount(), null))
                            .responseCode().code();
                    Statistics.label("respuesta del credito").collect(code);
                    out.add(code);
                }
                default -> throw new IllegalStateException("sin resolver: " + op);
            }
        }
        for (long acc : opened) {
            out.add("BAL " + acc + " " + store.balanceOf(accountId(acc)) + " " + store.heldFor(accountId(acc)) + " "
                    + store.pinTries(token(acc)));
        }
        out.add("SUM " + store.totalSum());
        return out;
    }

    // ---- Lean: modelo ejecutable por stdin/stdout ----

    /** La huella del modelo es una funcion inyectiva de los campos que cambian en el generador. */
    private static long fp(long account, long amount) {
        return account * 1_000_000 + amount;
    }

    private static List<String> runLean(List<Op> ops) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(modelExe.toString()).redirectErrorStream(true).start();
        try (Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.US_ASCII)) {
            for (Op op : ops) {
                w.write(switch (op) {
                    case Open o -> "OPEN " + o.account() + " " + o.limit() + " " + (o.pin() ? 1 : 0);
                    case Fund f -> "FUND " + f.account() + " " + f.amount();
                    case Auth a -> "AUTH " + a.terminal() + " " + a.stan() + " " + fp(a.account(), a.amount()) + " "
                            + a.account() + " " + a.amount() + " " + (a.macValid() ? 1 : 0) + " " + (a.pinOk() ? 1 : 0);
                    case Rev r -> "REV " + r.terminal() + " " + r.stan() + " " + fp(r.account(), r.amount()) + " "
                            + r.account() + " " + r.amount() + " " + (r.macValid() ? 1 : 0) + " " + r.keep();
                    case Adv a -> "ADV " + a.terminal() + " " + a.stan() + " " + fp(a.account(), a.amount()) + " "
                            + a.account() + " " + a.amount();
                    case Cap c -> "CAP " + c.terminal() + " " + c.stan();
                    case Credit c -> "CRED " + c.terminal() + " " + c.stan() + " " + fp(c.account(), c.amount()) + " "
                            + c.account() + " " + c.amount();
                    default -> throw new IllegalStateException("sin resolver: " + op);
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

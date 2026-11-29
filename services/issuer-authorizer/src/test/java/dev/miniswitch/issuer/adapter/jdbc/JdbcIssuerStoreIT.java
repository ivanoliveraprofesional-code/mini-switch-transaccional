package dev.miniswitch.issuer.adapter.jdbc;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.TransactionRunner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.DockerClientFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Invariantes del ledger y de la idempotencia contra PostgreSQL real (spec M1, criterios C1..C6). */
class JdbcIssuerStoreIT {

    static PostgresFixture db;
    static AuthorizationEngine engine;
    static FundingService funding;
    static JdbcLedgerReader reader;
    static final AtomicInteger seq = new AtomicInteger();

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        db = new PostgresFixture();
        TransactionRunner tx = PostgresFixture.tx(db.appDs);
        Clock clock = Clock.systemUTC();
        engine = new AuthorizationEngine(db.appStore(), tx, clock);
        funding = new FundingService(db.appStore(), tx, clock);
        reader = new JdbcLedgerReader(JdbcClient.create(db.appDs));
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    /** Cuenta nueva por test para que los tests sean independientes. */
    static String[] newCustomer(long fund, long dailyLimit) {
        int n = seq.incrementAndGet();
        String acc = "ACC-IT-" + n;
        String body = "411111" + String.format("%09d", n);
        char check = dev.miniswitch.common.pan.Luhn.checkDigit(body);
        String token = body + (char) ('0' + (check - '0' + 1) % 10);
        db.customer(acc, token, dailyLimit);
        if (fund > 0) {
            funding.fund(acc, fund, "alta");
        }
        return new String[] {acc, token};
    }

    static AuthorizationRequest withdrawal(String token, String terminal, int stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken(token), Money.of(amount, "032"),
                "1125134900", String.format("%06d", stan), "104900", "1125",
                String.format("%012d", stan), terminal, null, null);
    }

    @Test
    void c1_aprobacionDejaLedgerBalanceadoYCadenaValida() {
        String[] c = newCustomer(30_000, 50_000);
        AuthorizationResponse r = engine.authorize(withdrawal(c[1], "T-C1", 1, 10_000));
        assertThat(r.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(r.availableBalance()).isEqualTo(20_000);
        assertThat(db.app().sql("SELECT count(*) FROM outbox_event WHERE aggregate_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(1);
        assertThat(reader.totalSum()).isZero();
        dev.miniswitch.issuer.ledger.ShardedChainVerifier.Result chain = reader.verifyChain();
        assertThat(chain.valid()).as(chain.reason()).isTrue();
        assertThat(chain.heads()).as("cabezas recalculadas == guardadas (ADR 0033)").isEqualTo(reader.storedChainHeads());
    }

    /** P2/P3 (spec preparacion-m4): el contexto de la traza se guarda con el evento; sin traza, vacio. */
    @Test
    void c1b_elEventoDelOutboxGuardaElContextoDeLaTrazaEnCurso() {
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        var conTraza = new JdbcIssuerStore(JdbcClient.create(db.appDs), new tools.jackson.databind.ObjectMapper(),
                () -> java.util.Map.of("traceparent", traceparent, "baggage", "rrn=533010000777"));
        UUID id = UUID.randomUUID();
        PostgresFixture.tx(db.appDs).inTransaction(() -> {
            conTraza.enqueue(new dev.miniswitch.issuer.domain.OutboxEvent(id, "ACC-C1B", "HoldPlaced",
                    java.util.Map.of("rrn", "533010000777"), java.time.Instant.now()));
            return null;
        });
        assertThat(db.app().sql("SELECT trace_context->>'traceparent' FROM outbox_event WHERE event_id = :id")
                .param("id", id).query(String.class).single()).isEqualTo(traceparent);

        UUID sinTraza = UUID.randomUUID();
        PostgresFixture.tx(db.appDs).inTransaction(() -> {
            db.appStore().enqueue(new dev.miniswitch.issuer.domain.OutboxEvent(sinTraza, "ACC-C1B", "Funded",
                    java.util.Map.of(), java.time.Instant.now()));
            return null;
        });
        assertThat(db.app().sql("SELECT trace_context::text FROM outbox_event WHERE event_id = :id")
                .param("id", sinTraza).query(String.class).single()).isEqualTo("{}");
    }

    @Test
    void c2_duplicadosConcurrentesGeneranUnSoloEfecto() throws Exception {
        String[] c = newCustomer(100_000, 1_000_000);
        AuthorizationRequest req = withdrawal(c[1], "T-C2", 7, 1_000);
        List<AuthorizationResponse> responses = runConcurrently(32, () -> engine.authorize(req));
        assertThat(responses).allSatisfy(r -> assertThat(r).isEqualTo(responses.get(0)));
        assertThat(responses.get(0).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(db.app().sql("SELECT count(*) FROM hold WHERE account_id = :a").param("a", c[0])
                .query(Long.class).single()).isEqualTo(1);
        assertThat(funding).isNotNull();
        assertThat(reader.totalSum()).isZero();
    }

    @Test
    void c3_retirosConcurrentesNuncaSobregiranNiExcedenElLimite() throws Exception {
        String[] c = newCustomer(25_000, 20_000);
        AtomicInteger stan = new AtomicInteger(100);
        List<AuthorizationResponse> responses = runConcurrently(40,
                () -> engine.authorize(withdrawal(c[1], "T-C3", stan.incrementAndGet(), 1_000)));
        long approved = responses.stream().filter(r -> r.responseCode().isApproved()).count();
        // el limite diario (20.000) es mas restrictivo que el saldo (25.000)
        assertThat(approved).isEqualTo(20);
        assertThat(responses).filteredOn(r -> !r.responseCode().isApproved())
                .allSatisfy(r -> assertThat(r.responseCode()).isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT));
        long available = db.app().sql("SELECT sum(amount_minor) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single();
        assertThat(available).isEqualTo(5_000);

        String[] poor = newCustomer(3_500, 1_000_000);
        List<AuthorizationResponse> r2 = runConcurrently(20,
                () -> engine.authorize(withdrawal(poor[1], "T-C3b", stan.incrementAndGet(), 1_000)));
        assertThat(r2.stream().filter(r -> r.responseCode().isApproved()).count()).isEqualTo(3);
        assertThat(reader.totalSum()).isZero();
        assertThat(reader.verifyChain().valid()).isTrue();
    }

    @Test
    void c4_elUsuarioDeAplicacionNoPuedeModificarNiBorrarElLedger() {
        newCustomer(1_000, 0);
        assertThatThrownBy(() -> db.app().sql("UPDATE ledger_entry SET amount_minor = amount_minor * 2").update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> db.app().sql("DELETE FROM ledger_journal").update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> db.app().sql("TRUNCATE ledger_entry").update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> db.app().sql("ALTER TABLE ledger_entry DISABLE TRIGGER ALL").update())
                .rootCause().hasMessageContaining("must be owner");
    }

    @Test
    void c5_niSiquieraElOwnerPuedeModificarElLedgerYUnJournalDesbalanceadoNoCommitea() {
        newCustomer(1_000, 0);
        assertThatThrownBy(() -> db.owner().sql("UPDATE ledger_entry SET amount_minor = 1").update())
                .rootCause().hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.owner().sql("DELETE FROM ledger_entry").update())
                .rootCause().hasMessageContaining("append-only");

        UUID id = UUID.randomUUID();
        // Una sola invocacion en la lambda: lo que tiene que fallar es el commit (trigger diferido de balance).
        assertThatThrownBy(() -> commitJournalDesbalanceado(id))
                .isInstanceOf(SQLException.class).hasMessageContaining("desbalanceado");
    }

    /** Con el owner (sin pasar por la app): un journal de una sola pata, que solo se detecta al commit. */
    private void commitJournalDesbalanceado(UUID id) throws SQLException {
        try (Connection c = db.ownerDs.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("INSERT INTO ledger_journal (journal_id, seq, kind, business_date, created_at, prev_hash, entry_hash)"
                    + " VALUES ('" + id + "', 999999, 'HOLD', current_date, now(), repeat('0',64), repeat('f',64))");
            s.execute("INSERT INTO ledger_entry VALUES ('" + id + "', 1, 'SYS-HOLDS', 100)");
            c.commit();
        }
    }

    @Test
    void c6_unaManipulacionConPrivilegiosDeSuperusuarioSeDetectaEnLaCadena() throws Exception {
        // Base propia: este test rompe el ledger a proposito y no debe contaminar a los demas.
        try (PostgresFixture own = new PostgresFixture()) {
            TransactionRunner tx = PostgresFixture.tx(own.appDs);
            AuthorizationEngine e = new AuthorizationEngine(own.appStore(), tx, Clock.systemUTC());
            JdbcLedgerReader r = new JdbcLedgerReader(JdbcClient.create(own.appDs));
            String token = "4111110000000017";
            own.customer("ACC-C6", token, 50_000);
            new FundingService(own.appStore(), tx, Clock.systemUTC()).fund("ACC-C6", 10_000, "alta");
            e.authorize(withdrawal(token, "T-C6", 1, 4_000));
            assertThat(r.verifyChain().valid()).isTrue();

            // Atacante con superusuario: apaga triggers y cambia el retiro de 4.000 a 400 (balanceado).
            try (Connection conn = own.ownerDs.getConnection(); Statement s = conn.createStatement()) {
                s.execute("ALTER TABLE ledger_entry DISABLE TRIGGER USER");
                s.execute("UPDATE ledger_entry e SET amount_minor = sign(amount_minor) * 400 FROM ledger_journal j"
                        + " WHERE e.journal_id = j.journal_id AND j.kind = 'HOLD'");
                s.execute("ALTER TABLE ledger_entry ENABLE TRIGGER USER");
            }
            dev.miniswitch.issuer.ledger.ShardedChainVerifier.Result result = r.verifyChain();
            assertThat(result.valid()).isFalse();
            assertThat(result.firstBrokenSeq()).contains(2L);
            assertThat(result.reason()).contains("entry_hash");
            // La manipulacion balanceada no se ve en la suma total: por eso hace falta la cadena.
            assertThat(r.totalSum()).isZero();
        }
    }

    @Test
    void c7_originalYReversoConcurrentesNuncaDejanUnHoldActivo() throws Exception {
        String[] c = newCustomer(100_000, 1_000_000);
        for (int i = 1; i <= 25; i++) {
            AuthorizationRequest original = withdrawal(c[1], "T-C7", i, 1_000);
            List<Object> results = runConcurrently(2, new Callable<>() {
                final java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean();

                @Override
                public Object call() {
                    return first.compareAndSet(false, true) ? engine.authorize(original)
                            : engine.reverse(original.asReversal());
                }
            });
            AuthorizationResponse auth = results.stream().filter(AuthorizationResponse.class::isInstance)
                    .map(AuthorizationResponse.class::cast).findFirst().orElseThrow();
            var rev = results.stream().filter(AuthorizationEngine.ReversalResult.class::isInstance)
                    .map(AuthorizationEngine.ReversalResult.class::cast).findFirst().orElseThrow();
            // Solo dos resultados validos: la original gano (aprobada y luego liberada) o el reverso gano (lapida, 12).
            if (auth.responseCode() == ResponseCode.APPROVED) {
                assertThat(rev.effect()).isEqualTo(AuthorizationEngine.ReversalEffect.RELEASED);
            } else {
                assertThat(auth.responseCode()).isEqualTo(ResponseCode.INVALID_TRANSACTION);
                assertThat(rev.effect()).isEqualTo(AuthorizationEngine.ReversalEffect.TOMBSTONE);
            }
        }
        assertThat(db.app().sql("SELECT count(*) FROM hold WHERE account_id = :a AND status = 'ACTIVE'")
                .param("a", c[0]).query(Long.class).single()).isZero();
        assertThat(db.app().sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(100_000);
        assertThat(reader.totalSum()).isZero();
        assertThat(reader.verifyChain().valid()).isTrue();
    }

    @Test
    void c8_reversoEnPostgresLiberaConElRolDeAplicacionYLaOriginalTardiaRecibe12() {
        String[] c = newCustomer(50_000, 1_000_000);
        AuthorizationRequest original = withdrawal(c[1], "T-C8", 1, 20_000);
        assertThat(engine.authorize(original).responseCode()).isEqualTo(ResponseCode.APPROVED);
        var rev = engine.reverse(original.asReversal());
        assertThat(rev.effect()).isEqualTo(AuthorizationEngine.ReversalEffect.RELEASED);
        assertThat(engine.reverse(original.asReversal()).effect()).isEqualTo(AuthorizationEngine.ReversalEffect.DUPLICATE);
        assertThat(db.app().sql("SELECT status FROM hold WHERE account_id = :a").param("a", c[0])
                .query(String.class).single()).isEqualTo("RELEASED");
        assertThat(db.app().sql("""
                        SELECT count(*) FROM ledger_journal j JOIN ledger_entry e ON e.journal_id = j.journal_id
                         WHERE j.kind = 'HOLD_RELEASE' AND e.account_id = :a""")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(1);
        assertThat(db.app().sql("SELECT count(*) FROM outbox_event WHERE event_type = 'HoldReleased' AND aggregate_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(1);

        AuthorizationRequest huerfana = withdrawal(c[1], "T-C8", 2, 5_000);
        assertThat(engine.reverse(huerfana.asReversal()).effect()).isEqualTo(AuthorizationEngine.ReversalEffect.TOMBSTONE);
        assertThat(engine.authorize(huerfana).responseCode()).isEqualTo(ResponseCode.INVALID_TRANSACTION);
        assertThat(db.app().sql("SELECT count(*) FROM hold WHERE account_id = :a").param("a", c[0])
                .query(Long.class).single()).isEqualTo(1);
        assertThat(reader.totalSum()).isZero();
        assertThat(reader.verifyChain().valid()).isTrue();
    }

    @Test
    void c9_pinConElRolDeAplicacionCuentaIntentosBloqueaYNoPuedeTocarElPvv() {
        String[] c = newCustomer(50_000, 1_000_000);
        db.owner().sql("INSERT INTO card_pin (pan_token, pvv, pvki) VALUES (:t, '4321', 1)").param("t", c[1]).update();
        dev.miniswitch.issuer.domain.PinVerification pins = (token, block, pvv, pvki) ->
                "AA".equals(block) ? dev.miniswitch.issuer.domain.PinVerification.Result.MATCH
                        : dev.miniswitch.issuer.domain.PinVerification.Result.MISMATCH;
        AuthorizationEngine conPin = new AuthorizationEngine(db.appStore(), PostgresFixture.tx(db.appDs),
                Clock.systemUTC(), pins);
        java.util.function.IntFunction<AuthorizationRequest> bad = stan -> new AuthorizationRequest("0200", "011000",
                new PanToken(c[1]), Money.of(1_000, "032"), "1125134900", String.format("%06d", stan), "104900",
                "1125", String.format("%012d", stan), "T-C9", null, "BB");
        assertThat(conPin.authorize(bad.apply(1)).responseCode()).isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(conPin.authorize(bad.apply(2)).responseCode()).isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(conPin.authorize(bad.apply(3)).responseCode()).isEqualTo(ResponseCode.PIN_TRIES_EXCEEDED);
        assertThat(db.app().sql("SELECT failed_tries FROM card_pin WHERE pan_token = :t").param("t", c[1])
                .query(Integer.class).single()).isEqualTo(3);
        // minimo privilegio: la app solo puede tocar el contador, nunca el PVV
        assertThatThrownBy(() -> db.app().sql("UPDATE card_pin SET pvv = '0000' WHERE pan_token = :t")
                .param("t", c[1]).update()).rootCause().hasMessageContaining("permission denied");
        assertThat(reader.totalSum()).isZero();
    }

    @Test
    void c10_adviceDeStipEnPostgresCreaHoldForzadoYLaOriginalTardiaNoDebitaDosVeces() {
        String[] c = newCustomer(10_000, 1_000_000);
        AuthorizationRequest stip = withdrawal(c[1], "T-C10", 1, 25_000);
        assertThat(engine.advise(stip, "S12345").effect()).isEqualTo(AuthorizationEngine.AdviceEffect.FORCED_HOLD);
        AuthorizationResponse tardia = engine.authorize(stip);
        assertThat(tardia.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(tardia.authorizationId()).isEqualTo("S12345");
        assertThat(db.app().sql("SELECT count(*) FROM hold WHERE account_id = :a AND stand_in").param("a", c[0])
                .query(Long.class).single()).isEqualTo(1);
        assertThat(db.app().sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(-15_000);
        // el reverso de la operacion de STIP (no dispenso) libera el hold forzado
        assertThat(engine.reverse(stip.asReversal()).effect()).isEqualTo(AuthorizationEngine.ReversalEffect.RELEASED);
        assertThat(reader.totalSum()).isZero();
        assertThat(reader.verifyChain().valid()).isTrue();
    }

    @Test
    void c11_reversoParcialReduceElHoldYLaBaseImpideQueCrezca() {
        String[] c = newCustomer(50_000, 1_000_000);
        AuthorizationRequest original = withdrawal(c[1], "T-C11", 1, 20_000);
        engine.authorize(original);
        assertThat(engine.reverse(original.asReversal().withReplacementAmount(5_000)).effect())
                .isEqualTo(AuthorizationEngine.ReversalEffect.PARTIAL);
        assertThat(db.app().sql("SELECT amount_minor FROM hold WHERE account_id = :a").param("a", c[0])
                .query(Long.class).single()).isEqualTo(5_000);
        assertThat(db.app().sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(45_000);
        assertThatThrownBy(() -> db.app().sql("UPDATE hold SET amount_minor = 999999 WHERE account_id = :a")
                .param("a", c[0]).update()).rootCause().hasMessageContaining("solo puede reducirse");
        assertThat(reader.totalSum()).isZero();
    }

    @Test
    void c12_creditoDeDepositoQrConcurrenteSeAcreditaUnaSolaVezContraLaCajaDeTerminales() throws Exception {
        String[] c = newCustomer(0, 1_000_000);
        AuthorizationRequest credit = new AuthorizationRequest("0220", "210000", new PanToken(c[1]),
                Money.of(7_500, "032"), "1125134900", "000012", "104900", "1125", "000000000012", "QRSRV001",
                "ATM00001", null);
        List<AuthorizationResponse> results = runConcurrently(8, () -> engine.credit(credit));
        assertThat(results).allMatch(r -> r.responseCode() == ResponseCode.APPROVED);
        assertThat(db.app().sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(7_500);
        assertThat(db.app().sql("""
                        SELECT count(*) FROM ledger_journal j JOIN ledger_entry e ON e.journal_id = j.journal_id
                        WHERE j.kind = 'DEPOSIT' AND e.account_id = 'SYS-ATM-CASH' AND j.reference = :r""")
                .param("r", credit.rrn()).query(Long.class).single()).isEqualTo(1);
        assertThat(reader.totalSum()).isZero();
    }

    @Test
    void c13_clearingEnPostgresCapturaUnaVezNoDevuelvePlataAnteUnReversoTardioYLaPurgaRespetaLaVentana() {
        String[] c = newCustomer(40_000, 1_000_000);
        AuthorizationRequest original = withdrawal(c[1], "T-C13", 1, 12_000);
        engine.authorize(original);
        var clearing = new dev.miniswitch.issuer.domain.ClearingService(db.appStore(), engine);
        java.time.LocalDate day = java.time.LocalDate.now(java.time.ZoneId.of("America/Argentina/Buenos_Aires"));
        var first = clearing.captureDay(day.plusDays(1));
        assertThat(first.captured()).isGreaterThanOrEqualTo(1);
        assertThat(engine.capture(original.idempotencyKey(), day).effect())
                .isEqualTo(AuthorizationEngine.CaptureEffect.ALREADY_CAPTURED);
        assertThat(db.app().sql("SELECT status FROM hold WHERE account_id = :a").param("a", c[0])
                .query(String.class).single()).isEqualTo("CAPTURED");
        assertThat(engine.reverse(original.asReversal()).effect()).isEqualTo(AuthorizationEngine.ReversalEffect.NO_EFFECT);
        assertThat(db.app().sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", c[0]).query(Long.class).single()).isEqualTo(28_000);
        assertThat(reader.totalSum()).isZero();
        // purga: el rol de la aplicacion solo puede purgar por la funcion, que exige 300-360 dias. Con mas de un anio
        // la clave (MMDD) volveria a existir cuando se repite la fecha y una transaccion legitima recibiria 94.
        assertThatThrownBy(() -> db.appStore().purgeProcessed(30)).rootCause().hasMessageContaining("300 dias");
        assertThatThrownBy(() -> db.appStore().purgeProcessed(400)).rootCause().hasMessageContaining("360 dias");
        db.owner().sql("""
                        INSERT INTO processed_message (terminal_id, stan, local_date, mti_base, rrn, fingerprint,
                                                       response_code, received_at, completed_at)
                        VALUES ('T-C13-VIEJA', '000001', '1126', '0200', 'RRN-C13-VIEJA', repeat('0', 64), '00',
                                now() - interval '340 days', now() - interval '340 days')""").update();
        long recientes = db.app().sql("SELECT count(*) FROM processed_message WHERE terminal_id <> 'T-C13-VIEJA'")
                .query(Long.class).single();
        assertThat(db.appStore().purgeProcessed(330)).isEqualTo(1);
        assertThat(db.app().sql("SELECT count(*) FROM processed_message").query(Long.class).single())
                .isEqualTo(recientes);
        assertThatThrownBy(() -> db.app().sql("DELETE FROM processed_message").update())
                .rootCause().hasMessageContaining("permission denied");
    }

    private static <T> List<T> runConcurrently(int n, Callable<T> task) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get());
            }
            return out;
        }
    }

    /**
     * Spec M4: la captura del dia en paralelo (16 a la vez, como en produccion) captura cada hold una sola vez, deja
     * la cadena valida y repetirla no captura nada (teorema 8, captura idempotente).
     */
    @Test
    void c14_laCapturaEnParaleloCapturaCadaHoldUnaVezYLaCadenaQuedaValida() {
        java.util.List<String> accounts = new java.util.ArrayList<>();
        for (int a = 0; a < 12; a++) {
            String[] c = newCustomer(100_000, 1_000_000);
            accounts.add(c[0]);
            for (int i = 0; i < 5; i++) {
                assertThat(engine.authorize(withdrawal(c[1], "T-C14", a * 10 + i + 1, 1_000)).responseCode())
                        .isEqualTo(ResponseCode.APPROVED);
            }
        }
        var clearing = new dev.miniswitch.issuer.domain.ClearingService(db.appStore(), engine,
                dev.miniswitch.issuer.domain.ClearingService.DEFAULT_PARALLELISM);
        java.time.LocalDate day = java.time.LocalDate.now(java.time.ZoneId.of("America/Argentina/Buenos_Aires"));
        var first = clearing.captureDay(day.plusDays(1));
        assertThat(first.captured()).isGreaterThanOrEqualTo(60);
        assertThat(db.app().sql("SELECT count(*) FROM hold WHERE terminal_id = 'T-C14' AND status = 'CAPTURED'")
                .query(Long.class).single()).isEqualTo(60);
        assertThat(clearing.captureDay(day.plusDays(1)).captured()).as("repetir no captura de nuevo").isZero();
        assertThat(reader.totalSum()).isZero();
        assertThat(reader.verifyChain().valid()).isTrue();
    }
}

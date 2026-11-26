package dev.miniswitch.router;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.router.adapter.JdbcStipCounter;
import dev.miniswitch.router.routing.StandInProcessor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Acumulado de STIP compartido entre instancias del router, contra Postgres real (ADR 0027, spec M2 S1–S5). */
class RouterStipIT {

    static final String APP_PASSWORD = "router-app-test-only";
    static final ZoneId ZONE = ZoneId.of("America/Argentina/Buenos_Aires");
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T15:00:00Z"), ZONE);
    static final LocalDate DAY = LocalDate.now(CLOCK);

    static PostgreSQLContainer<?> pg;
    static HikariDataSource owner;
    /** Dos pools = dos instancias del router sobre la misma base. */
    static HikariDataSource instanceA;
    static HikariDataSource instanceB;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new PostgreSQLContainer<>("postgres:17-alpine").withDatabaseName("router")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
        pg.start();
        owner = ds(pg.getUsername(), pg.getPassword());
        JdbcClient.create(owner).sql("CREATE ROLE router_app LOGIN PASSWORD '" + APP_PASSWORD + "'").update();
        JdbcClient.create(owner).sql("REVOKE CREATE ON SCHEMA public FROM PUBLIC").update();
        Flyway.configure().dataSource(owner).locations("classpath:db/migration/router").load().migrate();
        instanceA = ds("router_app", APP_PASSWORD);
        instanceB = ds("router_app", APP_PASSWORD);
    }

    @AfterAll
    static void stop() {
        for (HikariDataSource d : new HikariDataSource[] {instanceA, instanceB, owner}) {
            if (d != null) {
                d.close();
            }
        }
        if (pg != null) {
            pg.stop();
        }
    }

    static HikariDataSource ds(String user, String password) {
        HikariDataSource d = new HikariDataSource();
        d.setJdbcUrl(pg.getJdbcUrl());
        d.setUsername(user);
        d.setPassword(password);
        d.setMaximumPoolSize(16);
        return d;
    }

    static StandInProcessor router(HikariDataSource d, long dailyLimit) {
        return new StandInProcessor(true, 20_000, dailyLimit, CLOCK, new JdbcStipCounter(JdbcClient.create(d)));
    }

    static AuthorizationRequest purchase(String token, int stan, long amount) {
        String s = String.format("%06d", stan);
        return new AuthorizationRequest("0200", "000000", new PanToken(token), Money.of(amount, "032"), "1125150000",
                s, "120000", "1125", "RRN" + s, "POS00001", null, null);
    }

    @Test
    void s1_dosInstanciasConReservasConcurrentesNuncaSuperanElLimiteDiario() throws Exception {
        String token = "4111110000101112";
        StandInProcessor a = router(instanceA, 50_000);
        StandInProcessor b = router(instanceB, 50_000);
        AtomicInteger approved = new AtomicInteger();
        // 40 compras de 3.000 repartidas entre las dos instancias: entran 16 (48.000), nunca 17.
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                StandInProcessor instance = i % 2 == 0 ? a : b;
                int stan = i + 1;
                fs.add(pool.submit(() -> {
                    go.await();
                    if (instance.decide(purchase(token, stan, 3_000)).approved()) {
                        approved.incrementAndGet();
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : fs) {
                f.get();
            }
        }
        assertThat(approved.get()).isEqualTo(16);
        assertThat(new JdbcStipCounter(JdbcClient.create(instanceA)).used(token, DAY)).isEqualTo(48_000);
    }

    @Test
    void s2_conLaBaseDelRouterCaidaStipNoApruebaNada() {
        HikariDataSource down = new HikariDataSource();
        down.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/router");
        down.setUsername("router_app");
        down.setPassword(APP_PASSWORD);
        down.setConnectionTimeout(500);
        down.setInitializationFailTimeout(-1);
        try (down) {
            StandInProcessor.Result r = router(down, 50_000).decide(purchase("4111110000201112", 1, 1_000));
            assertThat(r.approved()).isFalse();
            assertThat(r.decision()).isEqualTo(StandInProcessor.Decision.DECLINED_COUNTER_UNAVAILABLE);
        }
    }

    @Test
    void s3_deshacerDevuelveLaReservaYNuncaDejaElAcumuladoNegativo() {
        String token = "4111110000301112";
        StandInProcessor a = router(instanceA, 20_000);
        AuthorizationRequest p = purchase(token, 1, 20_000);
        assertThat(a.decide(p).approved()).isTrue();
        assertThat(router(instanceB, 20_000).decide(purchase(token, 2, 1_000)).approved()).isFalse();
        a.undo(p);
        a.undo(p); // doble deshacer: no queda negativo (CHECK used_minor >= 0 y GREATEST)
        var counter = new JdbcStipCounter(JdbcClient.create(instanceB));
        assertThat(counter.used(token, DAY)).isZero();
        assertThat(router(instanceB, 20_000).decide(purchase(token, 3, 20_000)).approved()).isTrue();
    }

    @Test
    void s4_tarjetasYDiasDistintosNoCompartenAcumulado() {
        var counter = new JdbcStipCounter(JdbcClient.create(instanceA));
        assertThat(counter.tryReserve("4111110000401112", DAY, 10_000, 10_000)).isTrue();
        assertThat(counter.tryReserve("4111110000401112", DAY, 1, 10_000)).isFalse();
        assertThat(counter.tryReserve("4111110000501112", DAY, 10_000, 10_000)).isTrue();
        assertThat(counter.tryReserve("4111110000401112", DAY.plusDays(1), 10_000, 10_000)).isTrue();
        assertThat(counter.tryReserve("4111110000601112", DAY, 10_001, 10_000)).as("mayor al limite").isFalse();
        assertThat(counter.purgeBefore(DAY.plusDays(1))).isGreaterThanOrEqualTo(2);
        assertThat(counter.used("4111110000401112", DAY.plusDays(1))).isEqualTo(10_000);
    }

    @Test
    void s5_routerAppSoloTocaSuTablaDeAcumulados() {
        JdbcClient app = JdbcClient.create(instanceA);
        JdbcClient.create(owner).sql("CREATE TABLE IF NOT EXISTS ajena (x int)").update();
        assertThatThrownBy(() -> app.sql("SELECT count(*) FROM ajena").query(Long.class).single())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.sql("CREATE TABLE otra (x int)").update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.sql("INSERT INTO stip_daily_usage (pan_token, business_date, used_minor) "
                + "VALUES ('4111111111111111x', current_date, 1)").update()).as("solo tokens numericos").rootCause()
                .hasMessageContaining("violates check constraint");
    }
}

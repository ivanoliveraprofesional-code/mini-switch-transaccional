package dev.miniswitch.invariants;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.adapter.jdbc.JdbcIssuerStore;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.TransactionRunner;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A2 (spec M4): el verificador da verde con un ledger sano y detecta una violacion de cada invariante. Las violaciones
 * se fabrican como superusuario con los triggers apagados ({@code session_replication_role = replica}): justo lo que
 * la base no deja hacer por las buenas.
 */
class InvariantCheckerIT {

    static PostgreSQLContainer pg;
    static DriverManagerDataSource ds;
    JdbcClient su;
    InvariantChecker checker;
    AuthorizationEngine engine;

    /** Un solo Postgres para la clase (en el disco mecanico cada contenedor cuesta ~30 s); esquema nuevo por test. */
    @org.junit.jupiter.api.BeforeAll
    @SuppressWarnings("resource")
    static void container() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "sin Docker");
        pg = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("issuer")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
        pg.start();
        ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        JdbcClient.create(ds).sql("CREATE ROLE issuer_app LOGIN PASSWORD 'x'").update();
        JdbcClient.create(ds).sql("CREATE ROLE recon_ro LOGIN PASSWORD 'x'").update();
    }

    @org.junit.jupiter.api.AfterAll
    static void stopContainer() {
        if (pg != null) {
            pg.stop();
        }
    }

    @BeforeEach
    void start() {
        su = JdbcClient.create(ds);
        su.sql("DROP SCHEMA public CASCADE; CREATE SCHEMA public").update();
        Flyway.configure().dataSource(ds).locations("classpath:db/migration/issuer").cleanDisabled(true).load().migrate();
        TransactionTemplate t = new TransactionTemplate(new DataSourceTransactionManager(ds));
        TransactionRunner tx = new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                return t.execute(s -> work.get());
            }
        };
        JdbcIssuerStore store = new JdbcIssuerStore(su, new ObjectMapper());
        engine = new AuthorizationEngine(store, tx, Clock.systemUTC());
        su.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES ('ACC-1', 'CUSTOMER', '032', 100000)")
                .update();
        su.sql("INSERT INTO card (pan_token, account_id) VALUES ('4111110000001112', 'ACC-1')").update();
        new FundingService(store, tx, Clock.systemUTC()).fund("ACC-1", 50_000, "alta");
        checker = new InvariantChecker(ds);
    }

    static AuthorizationRequest withdrawal(int stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken("4111110000001112"), Money.of(amount, "032"),
                "1125134900", String.format("%06d", stan), "104900", "1125", String.format("%012d", stan), "ATM00001",
                null, null);
    }

    /** En UNA sentencia (cada llamada de este JdbcClient abre otra conexion): sin triggers solo para esta. */
    private void sinTriggers(String sql) {
        su.sql("SET session_replication_role = replica; " + sql + "; SET session_replication_role = origin").update();
    }

    @Test
    void unLedgerSanoNoTieneViolaciones() {
        assertThat(engine.authorize(withdrawal(1, 10_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        engine.reverse(withdrawal(2, 5_000).asReversal()); // lapida: sin efecto en el dinero
        assertThat(checker.ledger()).isEmpty();
        assertThat(checker.noMoneyHeldAfter91(List.of(String.format("%012d", 2)))).isEmpty();
    }

    @Test
    void detectaUnLedgerQueNoSumaCero() {
        engine.authorize(withdrawal(1, 10_000));
        sinTriggers("UPDATE ledger_entry SET amount_minor = amount_minor + 1 WHERE account_id = 'ACC-1' AND amount_minor < 0");
        assertThat(checker.balanced()).extracting(InvariantChecker.Violation::invariant).containsExactly("I1");
        assertThat(checker.chain()).as("cambiar un asiento rompe tambien la cadena").isNotEmpty();
    }

    @Test
    void detectaUnaCadenaRota() {
        engine.authorize(withdrawal(1, 10_000));
        sinTriggers("UPDATE ledger_journal SET reference = 'otra' WHERE seq = (SELECT max(seq) FROM ledger_journal)");
        assertThat(checker.chain()).extracting(InvariantChecker.Violation::invariant).containsExactly("I2");
    }

    @Test
    void detectaUnJournalCorruptoYUnaCabezaDeCadenaGuardadaDistinta() {
        engine.authorize(withdrawal(1, 10_000));
        assertThat(checker.chain()).isEmpty();
        // cabeza guardada de la cadena en uso cambiada (ADR 0033): la recalculada ya no coincide
        su.sql("UPDATE ledger_chain_shard SET head_hash = repeat('a', 64) WHERE seq > 0 AND chain = "
                + "(SELECT chain FROM ledger_journal WHERE chain IS NOT NULL ORDER BY seq DESC LIMIT 1)").update();
        assertThat(checker.chain()).extracting(InvariantChecker.Violation::detail).anyMatch(d -> d.contains("cabeza"));
        // un asiento borrado: el journal ya no se puede ni reconstruir (desbalanceado)
        sinTriggers("DELETE FROM ledger_entry WHERE line_no = 2 AND journal_id = "
                + "(SELECT journal_id FROM ledger_journal ORDER BY seq DESC LIMIT 1)");
        assertThat(checker.chain()).extracting(InvariantChecker.Violation::invariant).containsExactly("I2");
    }

    /**
     * La cadena se verifica sobre una foto: un journal que entra mientras se lee (el switch sigue operando) no se ve a
     * medias. Sin la foto, la cabeza guardada leida despues de los journals no coincidia (falso I2 del caos).
     */
    @Test
    void laVerificacionDeLaCadenaLeeUnaFotoAunqueElEmisorSigaOperando() {
        var reader = new dev.miniswitch.recon.adapter.JdbcLedgerReader(ds);
        long[] seen = reader.consistent(() -> {
            long before = su.sql("SELECT count(*) FROM ledger_journal").query(Long.class).single();
            reader.heads();
            // el emisor, en otro hilo (otra conexion), commitea en el medio de la lectura
            try {
                java.util.concurrent.CompletableFuture.runAsync(() -> engine.authorize(withdrawal(31, 1_000))).get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            long after = reader.journalsAfter(0, 100_000).size();
            return new long[] {before, after};
        });
        assertThat(seen[1]).as("la foto no ve el journal nuevo").isEqualTo(seen[0]);
        assertThat(checker.chain()).isEmpty();
    }

    /** La linea de comandos de la etapa carga: reporte de carga (RRN con 91) + conciliacion del dia. */
    @Test
    void laLineaDeComandosJuntaLedgerRrnCon91OutboxYConciliacion(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        engine.authorize(withdrawal(21, 1_000)); // aprobado: tiene hold
        java.nio.file.Path carga = dir.resolve("carga.json");
        java.nio.file.Files.writeString(carga, "{\"resumen\": {\"rrnsWith91\": [\"" + String.format("%012d", 21) + "\"]}}");
        java.nio.file.Path recon = dir.resolve("conciliacion.json");
        java.nio.file.Files.writeString(recon, "{\"run\": {\"chainValid\": true}, \"exceptions\": []}");

        var v = InvariantCheckerMain.check(ds, recon, List.of(carga));
        assertThat(v).extracting(InvariantChecker.Violation::invariant).contains("I4", "I5"); // 91 con hold; outbox sin publicar
        su.sql("UPDATE outbox_event SET published_at = now()").update();
        assertThat(InvariantCheckerMain.check(ds, null, List.of(dir.resolve("no-existe.json")))).isEmpty();
    }

    @Test
    void detectaUnDobleHoldYUnaRetencionQueNoCuadra() {
        engine.authorize(withdrawal(1, 10_000));
        sinTriggers("""
                INSERT INTO hold (hold_id, account_id, amount_minor, business_date, rrn, terminal_id, stan, journal_id,
                                  created_at, status)
                SELECT gen_random_uuid(), account_id, amount_minor, business_date, rrn, terminal_id, stan,
                       (SELECT journal_id FROM ledger_journal WHERE kind = 'FUNDING' LIMIT 1), created_at, status
                  FROM hold""");
        assertThat(checker.noDoubleEffect()).extracting(InvariantChecker.Violation::invariant).contains("I3");
        assertThat(checker.noDoubleEffect()).anyMatch(v -> v.detail().contains("SYS-HOLDS"));
    }

    @Test
    void detectaDineroRetenidoDespuesDeUn91() {
        engine.authorize(withdrawal(7, 3_000)); // aprobado en el emisor, pero la terminal recibio 91 y nadie reverso
        assertThat(checker.noMoneyHeldAfter91(List.of(String.format("%012d", 7))))
                .extracting(InvariantChecker.Violation::invariant).containsExactly("I4");
    }

    @Test
    void losHoldsActivosDeLaTerminalSonExactamenteLosAprobados() {
        engine.authorize(withdrawal(11, 1_000));
        engine.authorize(withdrawal(12, 1_000));
        String r11 = String.format("%012d", 11);
        String r12 = String.format("%012d", 12);
        assertThat(checker.activeHoldsMatch("ATM00001", Set.of(r11, r12))).isEmpty();
        assertThat(checker.activeHoldsMatch("ATM00001", Set.of(r11)))
                .as("hold de mas").extracting(InvariantChecker.Violation::detail).anyMatch(d -> d.contains(r12));
        assertThat(checker.activeHoldsMatch("ATM00001", Set.of(r11, r12, "000000000099")))
                .as("aprobado sin hold").extracting(InvariantChecker.Violation::detail)
                .anyMatch(d -> d.contains("000000000099"));
    }

    @Test
    void detectaEventosDelOutboxPerdidosOSinPublicar() {
        engine.authorize(withdrawal(1, 10_000));
        assertThat(checker.outboxDelivered(Set.of())).as("sin publicar").extracting(InvariantChecker.Violation::detail)
                .anyMatch(d -> d.contains("sin publicar"));
        su.sql("UPDATE outbox_event SET published_at = now()").update();
        List<UUID> ids = su.sql("SELECT event_id FROM outbox_event").query(UUID.class).list();
        assertThat(checker.outboxDelivered(Set.copyOf(ids))).isEmpty();
        assertThat(checker.outboxDelivered(Set.of())).extracting(InvariantChecker.Violation::detail)
                .anyMatch(d -> d.contains("no llegaron"));
    }

    @Test
    void laConciliacionSinCorridaODiferenciasDeDineroNoEsperadasEsViolacion() {
        su.sql("CREATE TABLE clearing_run (business_date date, chain_valid boolean)").update();
        su.sql("CREATE TABLE recon_exception (business_date date, kind text)").update();
        LocalDate hoy = LocalDate.of(2026, 11, 28);
        assertThat(InvariantChecker.reconciliation(su, hoy, Set.of())).extracting(InvariantChecker.Violation::detail)
                .anyMatch(d -> d.contains("no hubo corrida"));
        su.sql("INSERT INTO clearing_run VALUES ('2026-11-28', true)").update();
        su.sql("INSERT INTO recon_exception VALUES ('2026-11-28', 'DEBITO_SIN_DISPENSADO'), ('2026-11-28', 'TARDIO')")
                .update();
        assertThat(InvariantChecker.reconciliation(su, hoy, Set.of())).extracting(InvariantChecker.Violation::invariant)
                .containsExactly("I6");
        assertThat(InvariantChecker.reconciliation(su, hoy, Set.of("DEBITO_SIN_DISPENSADO")))
                .as("provocada a proposito por el escenario").isEmpty();
    }
}

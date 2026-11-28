package dev.miniswitch.recon;

import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.adapter.jdbc.JdbcIssuerStore;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.ClearingService;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.TransactionRunner;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Ports;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * clearing-recon real (HTTP + su Postgres con rol recon_app) contra el esquema real del emisor (migraciones V1–V7,
 * datos creados por el motor real del emisor, lectura con recon_ro). La captura usa el ClearingService del emisor.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "recon.events.enabled=false", "recon.clearing.scheduled=false", "management.server.port=0"})
class ClearingReconIT {

    static final LocalDate D = LocalDate.of(2026, 11, 25);
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T15:00:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));

    @Container
    static final PostgreSQLContainer ISSUER_DB = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("issuer")
            .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
    @Container
    static final PostgreSQLContainer RECON_DB = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("recon")
            .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));

    static Path clearingDir;
    /** mTLS real (ADR 0018): terminales suben su journal, svc/ops corre y consulta. */
    static TestPki pki;
    static AuthorizationEngine engine;
    static ClearingService issuerClearing;
    static JdbcClient issuerOwner;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        clearingDir = Files.createTempDirectory("clearing");
        pki = TestPki.create(Files.createTempDirectory("recon-it-pki"));
        pki.service("clearing-recon").springProperties().forEach((k, v) -> r.add(k, () -> v));
        r.add("spring.datasource.url", RECON_DB::getJdbcUrl);
        r.add("spring.datasource.username", () -> "recon_app");
        r.add("spring.datasource.password", () -> "recon_app_it");
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.flyway.user", RECON_DB::getUsername);
        r.add("spring.flyway.password", RECON_DB::getPassword);
        r.add("recon.ledger.url", ISSUER_DB::getJdbcUrl);
        r.add("recon.ledger.user", () -> "recon_ro");
        r.add("recon.ledger.password", () -> "recon_ro_it");
        r.add("recon.clearing.dir", () -> clearingDir.toString());
        // Sin Kafka en este test: el estado de terminales queda en el proceso (ADR 0030).
        r.add("recon.terminal-status-enabled", () -> "false");
        r.add("switch.kafka.password", () -> "sin-kafka-en-este-test");
    }

    @BeforeAll
    static void issuerSide() {
        var ownerDs = new DriverManagerDataSource(ISSUER_DB.getJdbcUrl(), ISSUER_DB.getUsername(), ISSUER_DB.getPassword());
        issuerOwner = JdbcClient.create(ownerDs);
        issuerOwner.sql("CREATE ROLE issuer_app LOGIN PASSWORD 'issuer_app_it'").update();
        issuerOwner.sql("CREATE ROLE recon_ro LOGIN PASSWORD 'recon_ro_it'").update();
        Flyway.configure().dataSource(ownerDs).locations("classpath:db/migration/issuer").load().migrate();
        JdbcClient.create(new DriverManagerDataSource(RECON_DB.getJdbcUrl(), RECON_DB.getUsername(), RECON_DB.getPassword()))
                .sql("CREATE ROLE recon_app LOGIN PASSWORD 'recon_app_it'").update();

        var appDs = new DriverManagerDataSource(ISSUER_DB.getJdbcUrl(), "issuer_app", "issuer_app_it");
        var store = new JdbcIssuerStore(JdbcClient.create(appDs), new ObjectMapper());
        TransactionTemplate t = new TransactionTemplate(new DataSourceTransactionManager(appDs));
        TransactionRunner tx = new TransactionRunner() {
            public <T> T inTransaction(Supplier<T> work) {
                return t.execute(s -> work.get());
            }
        };
        engine = new AuthorizationEngine(store, tx, CLOCK);
        issuerClearing = new ClearingService(store, engine);
        issuerOwner.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES ('ACC-R1', 'CUSTOMER', '032', 1000000)").update();
        issuerOwner.sql("INSERT INTO card (pan_token, account_id) VALUES ('4111110000001112', 'ACC-R1')").update();
        new FundingService(store, tx, CLOCK).fund("ACC-R1", 100_000, "alta");
    }

    static AuthorizationRequest withdrawal(String stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken("4111110000001112"), Money.of(amount, "032"),
                "1125150000", stan, "120000", "1125", "533015" + stan, "ATM00001", null, null);
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        Ports.IssuerClearing fakeIssuerClearing() {
            return (day, excluded) -> {
                var s = issuerClearing.captureDay(day, new HashSet<>(excluded));
                return new CaptureSummary(s.captured(), s.capturedAmount(), s.uncovered(), s.uncoveredAmount(),
                        s.alreadyCaptured());
            };
        }

        @Bean
        @Primary
        Ports.QrPort fakeQrPort() {
            return new Ports.QrPort() {
                public List<QrSession> open() {
                    return List.of();
                }

                public void decide(QrDecision d) {
                }

                public int relay() {
                    return 0;
                }

                public List<String> notCapturable() {
                    return List.of();
                }
            };
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    Ports.ReconStore store;

    /** Por defecto como operaciones (svc/ops). */
    RestClient http() {
        return http(pki.service("ops"));
    }

    RestClient http(TestPki.Material who) {
        TlsMaterial m = TlsMaterial.load(who.cert(), who.key(), who.ca(), who.terminalCa());
        var hc = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1)
                .sslContext(m.sslContext(TlsMaterial.Trust.SERVICES)).build();
        return RestClient.builder().baseUrl("https://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory(hc))
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {
                    throw new IllegalStateException("HTTP " + res.getStatusCode().value());
                }).build();
    }

    /** Lo que publicaria el relay del outbox del emisor en ledger.events (aca se lee de la tabla, sin Kafka). */
    void loadEventsFromIssuerOutbox() {
        issuerOwner.sql("SELECT event_id, event_type, payload::text AS p FROM outbox_event")
                .query((rs, n) -> {
                    store.saveEvent(rs.getObject("event_id", java.util.UUID.class), rs.getString("event_type"),
                            rs.getString("p"));
                    return 1;
                }).list();
    }

    @Test
    @Order(1)
    void unDiaCompletoCapturaEmiteElArchivoAncladoYDetectaElDebitoSinDispensado() throws Exception {
        engine.authorize(withdrawal("000001", 10_000));
        engine.authorize(withdrawal("000002", 4_000));       // la terminal no lo dispenso
        var reversed = withdrawal("000003", 2_000);
        engine.authorize(reversed);
        engine.reverse(reversed.asReversal());
        loadEventsFromIssuerOutbox();

        var body = Map.of("lines", List.of(Map.of("kind", "WITHDRAWAL", "stan", "000001", "amountMinor", 10_000)));
        RestClient atm1 = http(pki.terminal("ATM00001"));
        // Otra terminal (o un servicio) no puede subir el journal de ATM00001 (ADR 0018).
        assertThatThrownBy(() -> http(pki.terminal("ATM00002")).put()
                .uri("/v1/terminals/ATM00001/journal/2026-11-25")
                .body(body).retrieve().toBodilessEntity()).hasMessageContaining("403");
        assertThatThrownBy(() -> http().put().uri("/v1/terminals/ATM00001/journal/2026-11-25").body(body)
                .retrieve().toBodilessEntity()).hasMessageContaining("403");
        atm1.put().uri("/v1/terminals/ATM00001/journal/2026-11-25").body(body).retrieve().toBodilessEntity();
        assertThatThrownBy(() -> atm1.put().uri("/v1/terminals/ATM00001/journal/2026-11-25")
                .body(Map.of("lines", List.of())).retrieve().toBodilessEntity()).hasMessageContaining("409");
        assertThatThrownBy(() -> atm1.put().uri("/v1/terminals/ATM 01/journal/2026-11-25").body(body).retrieve()
                .toBodilessEntity()).hasMessageContaining("400");

        // Solo svc/ops corre el clearing a mano: una terminal recibe 403.
        assertThatThrownBy(() -> atm1.post().uri("/internal/v1/clearing/2026-11-25/run").retrieve().body(Map.class))
                .hasMessageContaining("403");
        Map<?, ?> run = http().post().uri("/internal/v1/clearing/2026-11-25/run").retrieve().body(Map.class);
        assertThat(run.get("chainValid")).isEqualTo(true);
        assertThat(((Map<?, ?>) run.get("capture")).get("captured")).isEqualTo(2);
        assertThat(run.get("fileLines")).isEqualTo(2);

        String file = Files.readString(clearingDir.resolve("clearing-20261125.csv"));
        assertThat(file).contains(",ATM00001,000001,533015000001,4111110000001112,", ",ATM00001,000002,")
                .contains("TRAILER,count=2,total_minor=14000").doesNotContain("SIN_EVENTO");
        Map<?, ?> day = http().get().uri("/internal/v1/clearing/2026-11-25").retrieve().body(Map.class);
        List<?> exceptions = (List<?>) day.get("exceptions");
        assertThat(exceptions).singleElement().satisfies(e -> {
            assertThat(((Map<?, ?>) e).get("kind")).isEqualTo("DEBITO_SIN_DISPENSADO");
            assertThat(((Map<?, ?>) e).get("stan")).isEqualTo("000002");
        });
        // D6 (ADR 0030): UNA diferencia de dinero no alcanza para poner la terminal en cuarentena (umbral 2).
        assertThat(http().get().uri("/internal/v1/terminals/ATM00001").retrieve().body(Map.class).get("status"))
                .isEqualTo("ACTIVE");

        // repetible: nada nuevo que capturar, mismo archivo
        Map<?, ?> again = http().post().uri("/internal/v1/clearing/2026-11-25/run").retrieve().body(Map.class);
        assertThat(again.get("fileSha256")).isEqualTo(run.get("fileSha256"));
        assertThat(((Map<?, ?>) again.get("capture")).get("captured")).isEqualTo(0);
    }

    @Test
    @Order(2)
    void elRolDeConciliacionNoPuedeEscribirElLedger() {
        JdbcClient ro = JdbcClient.create(new DriverManagerDataSource(ISSUER_DB.getJdbcUrl(), "recon_ro", "recon_ro_it"));
        assertThat(ro.sql("SELECT count(*) FROM ledger_journal").query(Long.class).single()).isPositive();
        assertThatThrownBy(() -> ro.sql("UPDATE hold SET status = 'RELEASED'").update())
                .rootCause().hasMessageContaining("permission denied");
    }

    @Test
    @Order(3)
    void unaReescrituraRetroactivaDelLedgerSeDetectaContraElAnclaYNoSeEmiteArchivo() throws Exception {
        Files.delete(clearingDir.resolve("clearing-20261125.csv"));
        // el owner (o un atacante con sus credenciales) desactiva las defensas y cambia un asiento historico
        issuerOwner.sql("ALTER TABLE ledger_entry DISABLE TRIGGER ALL").update();
        issuerOwner.sql("UPDATE ledger_entry SET amount_minor = amount_minor - 1 WHERE line_no = 1 AND amount_minor > 50000")
                .update();
        issuerOwner.sql("UPDATE ledger_entry SET amount_minor = amount_minor + 1 WHERE line_no = 2 AND amount_minor < -50000")
                .update();
        issuerOwner.sql("ALTER TABLE ledger_entry ENABLE TRIGGER ALL").update();

        Map<?, ?> run = http().post().uri("/internal/v1/clearing/2026-11-25/run").retrieve().body(Map.class);
        assertThat(run.get("chainValid")).isEqualTo(false);
        assertThat(Files.exists(clearingDir.resolve("clearing-20261125.csv"))).isFalse();
        assertThat(store.exceptionsOf(D)).extracting(e -> e.kind()).containsExactly("LEDGER_INVALIDO");
    }

    /** T11 (spec terminal comprometida): solo operaciones pone en cuarentena y libera, siguiendo la maquina de estados. */
    @Test
    void soloOperacionesPoneEnCuarentenaYLiberaUnaTerminal() {
        RestClient atm = http(pki.terminal("ATM00007"));
        assertThatThrownBy(() -> atm.post().uri("/internal/v1/terminals/ATM00007/release").retrieve()
                .toBodilessEntity()).hasMessageContaining("403");
        assertThatThrownBy(() -> atm.get().uri("/internal/v1/terminals/ATM00007").retrieve().toBodilessEntity())
                .hasMessageContaining("403");
        assertThatThrownBy(() -> http().post().uri("/internal/v1/terminals/ATM00007/release").retrieve()
                .toBodilessEntity()).as("release de una terminal activa: transicion invalida").hasMessageContaining("409");
        assertThat(http().post().uri("/internal/v1/terminals/ATM00007/quarantine").retrieve().body(Map.class)
                .get("status")).isEqualTo("QUARANTINED");
        Map<?, ?> view = http().get().uri("/internal/v1/terminals/ATM00007").retrieve().body(Map.class);
        assertThat(view.get("status")).isEqualTo("QUARANTINED");
        assertThat(view.get("reasons")).isEqualTo(List.of("OPS"));
        assertThat(http().post().uri("/internal/v1/terminals/ATM00007/release").retrieve().body(Map.class)
                .get("status")).isEqualTo("ACTIVE");
        assertThatThrownBy(() -> http().post().uri("/internal/v1/terminals/ATM 07/quarantine").retrieve()
                .toBodilessEntity()).hasMessageContaining("400");
    }
}

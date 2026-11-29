package dev.miniswitch.e2e;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.issuer.IssuerAuthorizerApplication;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.qr.QrServiceApplication;
import dev.miniswitch.qr.domain.QrService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * M3 de punta a punta: qr-service real (HTTP + su Postgres) contra el issuer-authorizer real (gRPC + ledger en su
 * Postgres). La plata se verifica en el ledger del emisor, no en qr-service.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class QrEndToEndIT {

    static final String ACCOUNT = "ACC-QR-1";
    static final String WALLET = "W-E2E-1";
    static final String ATM = "ATMQR001";

    PostgreSQLContainer issuerDb;
    PostgreSQLContainer qrDb;
    HikariDataSource issuerOwner;
    JdbcClient ledger;
    ConfigurableApplicationContext issuer;
    ConfigurableApplicationContext qr;
    String qrBase;
    QrService qrService;

    @BeforeAll
    @SuppressWarnings("resource")
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        issuerDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "issuer");
        qrDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "qr");
        Startables.deepStart(issuerDb, qrDb).join();

        issuerOwner = new HikariDataSource();
        issuerOwner.setJdbcUrl(E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_owner"));
        issuerOwner.setUsername(issuerDb.getUsername());
        issuerOwner.setPassword(issuerDb.getPassword());
        ledger = JdbcClient.create(issuerOwner);
        ledger.sql("CREATE ROLE issuer_app LOGIN PASSWORD 'issuer_app_e2e'").update();
        Flyway.configure().dataSource(issuerOwner).locations("classpath:db/migration/issuer").load().migrate();

        int grpcPort = freePort();
        Map<String, String> ip = E2eTls.service("issuer-authorizer");
        ip.put("spring.application.name", "issuer-authorizer");
        ip.put("spring.datasource.url", E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_app"));
        ip.put("spring.datasource.username", "issuer_app");
        ip.put("spring.datasource.password", "issuer_app_e2e");
        ip.put("spring.flyway.enabled", "false");
        ip.put("spring.kafka.bootstrap-servers", "127.0.0.1:1"); // el relay del outbox queda apagado
        ip.put("issuer.outbox.relay-enabled", "false");
        ip.put("issuer.business-zone", "America/Argentina/Buenos_Aires");
        ip.put("issuer.grpc-port", String.valueOf(grpcPort));
        issuer = start(IssuerAuthorizerApplication.class, ip);

        // Tarjeta virtual de la wallet: token sin PIN (no pasa Luhn, como todo token).
        String body = "411111" + "777000001";
        char check = Luhn.checkDigit(body);
        String token = body + (char) ('0' + (check - '0' + 1) % 10);
        ledger.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES (:a, 'CUSTOMER', '032', 500000)")
                .param("a", ACCOUNT).update();
        ledger.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a)").param("t", token).param("a", ACCOUNT)
                .update();
        issuer.getBean(FundingService.class).fund(ACCOUNT, 50_000, "alta-qr");

        JdbcClient qrOwner = JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                E2eTls.jdbc(qrDb, "qr-service", "qr_owner"), qrDb.getUsername(), qrDb.getPassword()));
        qrOwner.sql("CREATE ROLE qr_app LOGIN PASSWORD 'qr_app_e2e'").update();
        Map<String, String> qp = E2eTls.httpsService("qr-service", "want", "services-and-terminals");
        qp.put("spring.application.name", "qr-service");
        qp.put("spring.datasource.url", E2eTls.jdbc(qrDb, "qr-service", "qr_app"));
        qp.put("spring.datasource.username", "qr_app");
        qp.put("spring.datasource.password", "qr_app_e2e");
        qp.put("spring.flyway.enabled", "true");
        qp.put("spring.flyway.locations", "classpath:db/migration/qr");
        qp.put("spring.flyway.url", E2eTls.jdbc(qrDb, "qr-service", "qr_owner"));
        qp.put("spring.flyway.user", qrDb.getUsername());
        qp.put("spring.flyway.password", qrDb.getPassword());
        qp.put("qr.issuer-target", "localhost:" + grpcPort);
        qp.put("qr.token-key-base64", Base64.getEncoder().encodeToString(new byte[32]));
        qp.put("qr.relay-every", "1h"); // el test entrega el outbox a mano para ser determinista
        qp.put("qr.expire-every", "1h");
        // Este E2E no tiene Kafka: sin feed de terminal.status (ADR 0030). Con Kafka lo cubre ClearingEndToEndIT.
        qp.put("qr.terminal-status-enabled", "false");
        qp.putAll(E2eTls.walletProperties());
        qr = start(QrServiceApplication.class, qp);
        qrOwner.sql("INSERT INTO wallet_card (wallet_id, pan_token) VALUES (:w, :t)").param("w", WALLET)
                .param("t", token).update();

        qrBase = E2eTls.https(Integer.parseInt(qr.getEnvironment().getProperty("local.server.port")));
        qrService = qr.getBean(QrService.class);
    }

    private static ConfigurableApplicationContext start(Class<?> app, Map<String, String> props) {
        Map<String, Object> all = new HashMap<>(props);
        all.put("spring.config.location", "optional:classpath:/e2e-sin-config/");
        all.put("server.port", "0");
        all.put("management.server.port", "0");
        all.put("spring.main.banner-mode", "off");
        all.put("spring.threads.virtual.enabled", "true");
        String[] args = all.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new SpringApplicationBuilder(app).run(args);
    }

    @AfterAll
    void stop() {
        for (var c : new ConfigurableApplicationContext[]{qr, issuer}) {
            if (c != null) {
                c.close();
            }
        }
        if (issuerOwner != null) {
            issuerOwner.close();
        }
        if (issuerDb != null) {
            issuerDb.stop();
        }
        if (qrDb != null) {
            qrDb.stop();
        }
    }

    /**
     * Cada ruta con la identidad que la usaria en produccion (ADR 0018): la wallet con su token DPoP (ADR 0019), cada
     * terminal con el suyo y la API interna como svc/clearing-recon.
     */
    private RestClient as(String path) {
        if (path.startsWith("/internal/")) {
            return E2eTls.client(E2eTls.PKI.service("clearing-recon"), qrBase);
        }
        if (path.startsWith("/v1/terminals/")) {
            return E2eTls.client(E2eTls.PKI.terminal(path.split("/")[3]), qrBase);
        }
        return E2eTls.client(null, qrBase);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(String path, Object body) {
        if (path.startsWith("/v1/wallets/")) {
            // la wallet se identifica con su token DPoP (ADR 0019)
            return E2eTls.walletPost(E2eTls.WALLET_TOKENS.wallet(WALLET), qrBase, path, body);
        }
        return as(path).post().uri(path).body(body).retrieve().body(Map.class);
    }

    private long balance(String account) {
        return ledger.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", account).query(Long.class).single();
    }

    private long ledgerSum() {
        return ledger.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry").query(Long.class).single();
    }

    private Map<String, Object> scan(Map<String, Object> created) {
        return post("/v1/terminals/" + ATM + "/qr/scan", Map.of("qr", created.get("qr")));
    }

    @Test
    @Order(1)
    void extraccionQrRetieneEnElEmisorYQuedaDispensada() {
        var created = post("/v1/wallets/" + WALLET + "/qr/withdrawals", Map.of("amountMinor", 10_000, "currency", "032"));
        var s = scan(created);
        assertThat(s.get("state")).isEqualTo("AUTHORIZED");
        assertThat(balance(ACCOUNT)).isEqualTo(40_000);
        assertThat(ledger.sql("SELECT count(*) FROM hold WHERE account_id = :a AND terminal_id = 'QRSRV001'")
                .param("a", ACCOUNT).query(Long.class).single()).isEqualTo(1);
        var done = post("/v1/terminals/" + ATM + "/qr/sessions/" + created.get("sessionId") + "/dispense",
                Map.of("dispensed", true));
        assertThat(done.get("state")).isEqualTo("DISPENSED");
        assertThat(balance(ACCOUNT)).isEqualTo(40_000);
        assertThat(ledgerSum()).isZero();
    }

    @Test
    @Order(2)
    void siLaTerminalNoDispensaElReversoLlegaAlEmisorYDevuelveElSaldo() {
        var created = post("/v1/wallets/" + WALLET + "/qr/withdrawals", Map.of("amountMinor", 5_000, "currency", "032"));
        scan(created);
        assertThat(balance(ACCOUNT)).isEqualTo(35_000);
        post("/v1/terminals/" + ATM + "/qr/sessions/" + created.get("sessionId") + "/dispense",
                Map.of("dispensed", false));
        assertThat(qrService.relay(10)).isEqualTo(1);
        assertThat(balance(ACCOUNT)).isEqualTo(40_000);
        assertThat(qrService.relay(10)).isZero();
        assertThat(ledgerSum()).isZero();
    }

    @Test
    @Order(3)
    void depositoQrSoloAcreditaElImporteVerificadoYUnaSolaVez() {
        var created = post("/v1/wallets/" + WALLET + "/qr/deposits", Map.of("amountMinor", 25_000, "currency", "032"));
        String id = (String) created.get("sessionId");
        assertThat(scan(created).get("state")).isEqualTo("SCANNED");
        post("/v1/terminals/" + ATM + "/qr/sessions/" + id + "/count", Map.of("countedMinor", 24_000));
        assertThat(balance(ACCOUNT)).as("sin verificar no entra plata").isEqualTo(40_000);
        var verified = post("/internal/v1/qr/sessions/" + id + "/reconciliation",
                Map.of("outcome", "VERIFIED", "verifiedMinor", 24_000));
        assertThat(verified.get("state")).isEqualTo("CREDITED");
        assertThat(qrService.relay(10)).isEqualTo(1);
        assertThat(balance(ACCOUNT)).isEqualTo(64_000);
        assertThat(balance("SYS-ATM-CASH")).isEqualTo(-24_000);
        assertThat(qrService.relay(10)).isZero();
        assertThat(balance(ACCOUNT)).isEqualTo(64_000);
        assertThat(ledgerSum()).isZero();
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}

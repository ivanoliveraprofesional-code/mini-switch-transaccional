package dev.miniswitch.e2e;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.Topics;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.IssuerAuthorizerApplication;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.qr.QrServiceApplication;
import dev.miniswitch.recon.ClearingReconApplication;
import io.grpc.ManagedChannel;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * M5 de punta a punta, un dia completo con todo real: emisor (gRPC + ledger + outbox a Kafka), qr-service, Kafka como
 * event store y clearing-recon. La conciliacion cierra las sesiones QR con el reporte de la terminal, entrega sus
 * reversos y creditos ANTES de capturar, captura, verifica la cadena, ancla y emite el archivo.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClearingEndToEndIT {

    static final String ACCOUNT = "ACC-CLR-1";
    static final String WALLET = "W-CLR-1";
    static final String ATM = "ATMCLR01";
    static final ZoneId ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    dev.miniswitch.tls.testing.TlsContainers.Kafka kafka;
    PostgreSQLContainer issuerDb;
    PostgreSQLContainer qrDb;
    PostgreSQLContainer reconDb;
    HikariDataSource issuerOwner;
    JdbcClient ledger;
    ConfigurableApplicationContext issuer;
    ConfigurableApplicationContext qr;
    ConfigurableApplicationContext recon;
    ManagedChannel channel;
    Path clearingDir;
    String token;

    @BeforeAll
    @SuppressWarnings("resource")
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        issuerDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "issuer");
        qrDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "qr");
        reconDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "recon");
        Startables.deepStart(issuerDb, qrDb, reconDb).join();
        // Kafka con TLS y las ACL del switch: los topics los crea kafka/init.sh, igual que en el Compose.
        kafka = dev.miniswitch.tls.testing.TlsContainers.Kafka.start(E2eTls.PKI);

        issuerOwner = new HikariDataSource();
        issuerOwner.setJdbcUrl(E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_owner"));
        issuerOwner.setUsername(issuerDb.getUsername());
        issuerOwner.setPassword(issuerDb.getPassword());
        ledger = JdbcClient.create(issuerOwner);
        ledger.sql("CREATE ROLE issuer_app LOGIN PASSWORD 'issuer_app_e2e'").update();
        ledger.sql("CREATE ROLE recon_ro LOGIN PASSWORD 'recon_ro_e2e'").update();
        Flyway.configure().dataSource(issuerOwner).locations("classpath:db/migration/issuer").load().migrate();

        int grpcPort = freePort();
        Map<String, String> ip = E2eTls.service("issuer-authorizer");
        ip.put("spring.application.name", "issuer-authorizer");
        ip.put("spring.datasource.url", E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_app"));
        ip.put("spring.datasource.username", "issuer_app");
        ip.put("spring.datasource.password", "issuer_app_e2e");
        ip.put("spring.flyway.enabled", "false");
        ip.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        ip.put("spring.kafka.producer.key-serializer", "org.apache.kafka.common.serialization.StringSerializer");
        ip.put("spring.kafka.producer.value-serializer", "org.apache.kafka.common.serialization.StringSerializer");
        ip.put("spring.kafka.producer.acks", "all");
        ip.put("issuer.outbox.relay-enabled", "true");
        ip.put("issuer.outbox.poll-millis", "200");
        ip.put("issuer.business-zone", ZONE.getId());
        ip.put("issuer.grpc-port", String.valueOf(grpcPort));
        issuer = start(IssuerAuthorizerApplication.class, ip);
        // El test hace de router: entra al emisor con la identidad svc/switch-router (ADR 0018).
        channel = dev.miniswitch.tls.grpc.GrpcTls.channel("localhost:" + grpcPort,
                E2eTls.material(E2eTls.PKI.service("switch-router"))).build();

        String body = "411111" + "888000001";
        char check = Luhn.checkDigit(body);
        token = body + (char) ('0' + (check - '0' + 1) % 10);
        ledger.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES (:a, 'CUSTOMER', '032', 900000)")
                .param("a", ACCOUNT).update();
        ledger.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a)").param("t", token).param("a", ACCOUNT).update();
        issuer.getBean(FundingService.class).fund(ACCOUNT, 100_000, "alta-clr");

        JdbcClient qrOwner = JdbcClient.create(new DriverManagerDataSource(E2eTls.jdbc(qrDb, "qr-service", "qr_owner"), qrDb.getUsername(),
                qrDb.getPassword()));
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
        qp.put("qr.relay-every", "1h");
        qp.put("qr.expire-every", "1h");
        // ADR 0030: qr-service atiende terminales solo despues de leer terminal.status entero (del Kafka real).
        qp.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        qp.put("spring.kafka.consumer.key-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        qp.put("spring.kafka.consumer.value-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        qp.putAll(E2eTls.walletProperties());
        qr = start(QrServiceApplication.class, qp);
        awaitTerminalStatus(qr);
        qrOwner.sql("INSERT INTO wallet_card (wallet_id, pan_token) VALUES (:w, :t)").param("w", WALLET).param("t", token)
                .update();

        JdbcClient.create(new DriverManagerDataSource(E2eTls.jdbc(reconDb, "clearing-recon", "recon_owner"), reconDb.getUsername(), reconDb.getPassword()))
                .sql("CREATE ROLE recon_app LOGIN PASSWORD 'recon_app_e2e'").update();
        clearingDir = Files.createTempDirectory("clearing-e2e");
        Map<String, String> rp = E2eTls.httpsService("clearing-recon", "need", "services-and-terminals");
        rp.put("spring.application.name", "clearing-recon");
        rp.put("spring.datasource.url", E2eTls.jdbc(reconDb, "clearing-recon", "recon_app"));
        rp.put("spring.datasource.username", "recon_app");
        rp.put("spring.datasource.password", "recon_app_e2e");
        rp.put("spring.flyway.enabled", "true");
        rp.put("spring.flyway.locations", "classpath:db/migration/recon");
        rp.put("spring.flyway.url", E2eTls.jdbc(reconDb, "clearing-recon", "recon_owner"));
        rp.put("spring.flyway.user", reconDb.getUsername());
        rp.put("spring.flyway.password", reconDb.getPassword());
        rp.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        rp.put("spring.kafka.consumer.auto-offset-reset", "earliest");
        rp.put("spring.kafka.consumer.key-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        rp.put("spring.kafka.consumer.value-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        rp.put("recon.ledger.url", E2eTls.jdbc(issuerDb, "clearing-recon", "recon_ro"));
        rp.put("recon.ledger.user", "recon_ro");
        rp.put("recon.ledger.password", "recon_ro_e2e");
        rp.put("recon.issuer-target", "localhost:" + grpcPort);
        rp.put("recon.qr-url", E2eTls.https(Integer.parseInt(qr.getEnvironment().getProperty("local.server.port"))));
        rp.put("recon.clearing.dir", clearingDir.toString());
        rp.put("recon.clearing.scheduled", "false");
        recon = start(ClearingReconApplication.class, rp);
    }

    private static void awaitTerminalStatus(ConfigurableApplicationContext ctx) throws InterruptedException {
        if (!ctx.getBean(dev.miniswitch.terminal.TerminalStatusBoard.class).awaitCaughtUp(java.time.Duration.ofSeconds(60))) {
            throw new IllegalStateException("qr-service no leyo terminal.status");
        }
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
        if (channel != null) {
            channel.shutdownNow();
        }
        for (var c : new ConfigurableApplicationContext[]{recon, qr, issuer}) {
            if (c != null) {
                c.close();
            }
        }
        if (issuerOwner != null) {
            issuerOwner.close();
        }
        if (kafka != null) {
            kafka.close();
        }
        for (var c : new org.testcontainers.lifecycle.Startable[]{issuerDb, qrDb, reconDb}) {
            if (c != null) {
                c.stop();
            }
        }
    }

    private long balance(String account) {
        return ledger.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", account).query(Long.class).single();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> post(RestClient http, String path, Object body) {
        return http.post().uri(path).body(body).retrieve().body(Map.class);
    }

    @Test
    void unDiaCompletoConTarjetaYQrTerminaCapturadoConciliadoYAnclado() throws Exception {
        LocalDate today = LocalDate.now(ZONE);
        ZonedDateTime now = ZonedDateTime.now(ZONE);
        // Cada actor con su identidad (ADR 0018, ADR 0019): wallet con token DPoP, la terminal con su certificado, svc/ops.
        String qrBase = E2eTls.https(Integer.parseInt(qr.getEnvironment().getProperty("local.server.port")));
        String reconBase = E2eTls.https(Integer.parseInt(recon.getEnvironment().getProperty("local.server.port")));
        RestClient qrAtm = E2eTls.client(E2eTls.PKI.terminal(ATM), qrBase);
        RestClient reconAtm = E2eTls.client(E2eTls.PKI.terminal(ATM), reconBase);
        RestClient reconOps = E2eTls.client(E2eTls.PKI.service("ops"), reconBase);

        // 1) retiro con tarjeta 0200 (lo que haria el router) y lo dispensa la terminal
        var card = new AuthorizationRequest("0200", "011000", new PanToken(token), Money.of(10_000, "032"),
                now.format(DateTimeFormatter.ofPattern("MMddHHmmss")), "000001",
                now.format(DateTimeFormatter.ofPattern("HHmmss")), now.format(DateTimeFormatter.ofPattern("MMdd")),
                "CLR000000001", ATM, null, null);
        var resp = IssuerAuthorizationGrpc.newBlockingStub(channel).authorize(AuthorizationMessages.toProto(card));
        assertThat(resp.getResponseCode()).isEqualTo("00");

        // 2) dos extracciones QR (una dispensada, otra no) y un deposito QR contado por la terminal
        // la wallet con su token DPoP (ADR 0019)
        var w = E2eTls.WALLET_TOKENS.wallet(WALLET);
        var dispensed = E2eTls.walletPost(w, qrBase, "/v1/wallets/" + WALLET + "/qr/withdrawals", Map.of("amountMinor", 5_000, "currency", "032"));
        var notDispensed = E2eTls.walletPost(w, qrBase, "/v1/wallets/" + WALLET + "/qr/withdrawals", Map.of("amountMinor", 7_000, "currency", "032"));
        var deposit = E2eTls.walletPost(w, qrBase, "/v1/wallets/" + WALLET + "/qr/deposits", Map.of("amountMinor", 30_000, "currency", "032"));
        for (var s : List.of(dispensed, notDispensed, deposit)) {
            post(qrAtm, "/v1/terminals/" + ATM + "/qr/scan", Map.of("qr", s.get("qr")));
        }
        post(qrAtm, "/v1/terminals/" + ATM + "/qr/sessions/" + deposit.get("sessionId") + "/count",
                Map.of("countedMinor", 30_000));
        assertThat(balance(ACCOUNT)).isEqualTo(100_000 - 10_000 - 5_000 - 7_000);

        // 2b) reverso parcial (spec qr-reverso-parcial): una extraccion de 8.000 de la que la terminal informa que
        // entrego 3.000 (P1), y otra de 6.000 que la terminal no confirmo y su journal dice 2.500 (P8)
        var partialAtm = E2eTls.walletPost(w, qrBase, "/v1/wallets/" + WALLET + "/qr/withdrawals",
                Map.of("amountMinor", 8_000, "currency", "032"));
        var partialRecon = E2eTls.walletPost(w, qrBase, "/v1/wallets/" + WALLET + "/qr/withdrawals",
                Map.of("amountMinor", 6_000, "currency", "032"));
        for (var s : List.of(partialAtm, partialRecon)) {
            post(qrAtm, "/v1/terminals/" + ATM + "/qr/scan", Map.of("qr", s.get("qr")));
        }
        post(qrAtm, "/v1/terminals/" + ATM + "/qr/sessions/" + partialAtm.get("sessionId") + "/dispense",
                Map.of("dispensed", true, "dispensedMinor", 3_000));

        // 3) journal electronico de la terminal: dispenso el retiro y la primera QR; el deposito arqueado en 29.500;
        // las dos parciales con lo que entrego
        var lines = List.of(
                Map.of("kind", "WITHDRAWAL", "stan", "000001", "amountMinor", 10_000),
                Map.of("kind", "QR_WITHDRAWAL", "qrSession", dispensed.get("sessionId"), "amountMinor", 5_000),
                Map.of("kind", "QR_WITHDRAWAL", "qrSession", partialAtm.get("sessionId"), "amountMinor", 3_000),
                Map.of("kind", "QR_WITHDRAWAL", "qrSession", partialRecon.get("sessionId"), "amountMinor", 2_500),
                Map.of("kind", "QR_DEPOSIT", "qrSession", deposit.get("sessionId"), "amountMinor", 29_500));
        reconAtm.put().uri("/v1/terminals/" + ATM + "/journal/" + today).body(Map.of("lines", lines)).retrieve()
                .toBodilessEntity();

        // 4) los eventos del emisor llegan al event store por Kafka
        JdbcClient reconDbClient = JdbcClient.create(new DriverManagerDataSource(E2eTls.jdbc(reconDb, "clearing-recon", "recon_owner"),
                reconDb.getUsername(), reconDb.getPassword()));
        await().atMost(Duration.ofSeconds(60)).until(() -> reconDbClient
                .sql("SELECT count(*) FROM event_store WHERE event_type = 'HoldPlaced'").query(Long.class).single() == 5);

        // 5) corrida de clearing y conciliacion
        Map<?, ?> run = reconOps.post().uri("/internal/v1/clearing/" + today + "/run").retrieve().body(Map.class);
        assertThat(run.get("chainValid")).isEqualTo(true);
        assertThat(run.get("qrDecisions")).isEqualTo(4);

        // la QR no dispensada se reverso ANTES de capturar: el cliente recupera esos 7.000; de las parciales, la
        // diferencia (5.000 y 3.500): se captura solo lo entregado (P9)
        assertThat(((Map<?, ?>) run.get("capture")).get("captured")).isEqualTo(4);
        assertThat(balance(ACCOUNT)).isEqualTo(100_000 - 10_000 - 5_000 - 3_000 - 2_500 + 29_500);
        assertThat(balance("SYS-SETTLEMENT")).isEqualTo(20_500);
        assertThat(balance("SYS-ATM-CASH")).isEqualTo(-29_500);
        assertThat(balance("SYS-HOLDS")).isZero();
        assertThat(ledger.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry").query(Long.class).single())
                .isZero();

        String file = Files.readString(clearingDir.resolve("clearing-" + today.toString().replace("-", "") + ".csv"));
        assertThat(file).contains("," + ATM + ",000001,CLR000000001," + token + ",", ",QRSRV001,")
                .contains(",3000\n", ",2500\n")
                .contains("TRAILER,count=4,total_minor=20500").doesNotContain("SIN_EVENTO");

        Map<?, ?> day = reconOps.get().uri("/internal/v1/clearing/" + today).retrieve().body(Map.class);
        assertThat((List<?>) day.get("exceptions")).isEmpty();

        // repetir no mueve plata
        reconOps.post().uri("/internal/v1/clearing/" + today + "/run").retrieve().body(Map.class);
        assertThat(balance(ACCOUNT)).isEqualTo(109_000);
        assertThat(balance("SYS-SETTLEMENT")).isEqualTo(20_500);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}

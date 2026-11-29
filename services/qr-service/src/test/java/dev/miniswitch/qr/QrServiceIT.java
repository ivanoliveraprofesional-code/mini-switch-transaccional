package dev.miniswitch.qr;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.qr.domain.QrService;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.grpc.GrpcTls;
import dev.miniswitch.tls.testing.TestPki;
import dev.miniswitch.tls.testing.TlsContainers;
import dev.miniswitch.tls.testing.WalletTokens;
import com.nimbusds.jose.jwk.ECKey;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * qr-service real: HTTP + Postgres (Testcontainers, la app conecta con el rol de minimo privilegio qr_app) + un emisor
 * gRPC falso. Cubre el CAS en Postgres bajo concurrencia, el trigger de estados finales y la API.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "qr.expire-every=1h", "qr.relay-every=1h", "management.server.port=0",
        "qr.wallet.create-per-minute=3", "qr.wallet.ip-per-minute=200", "spring.data.redis.timeout=300ms",
        // M6 (ADR 0035): el cliente del test hace de ALB (127.0.0.1); sin X-Forwarded-* todo sigue igual
        "qr.trusted-proxies=127.0.0.1/32"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class QrServiceIT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("qr").withInitScript("qr-roles.sql")
            .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));

    /** PKI efimera: todo el trafico de este test va por mTLS real (ADR 0018). */
    static final TestPki PKI;
    static final FakeIssuer ISSUER = new FakeIssuer();
    static final Server GRPC;
    /** Emisor de identidad de prueba (ADR 0019) y Valkey con TLS del Compose (ADR 0034). */
    static final WalletTokens TOKENS = WalletTokens.start();
    static final String VALKEY_PASSWORD = "valkey-qr-test";
    static final GenericContainer<?> VALKEY;

    static {
        try {
            PKI = TestPki.create(Files.createTempDirectory("qr-it-pki"));
            VALKEY = TlsContainers.valkey(PKI, VALKEY_PASSWORD);
            VALKEY.start();
            GRPC = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                    .sslContext(GrpcTls.server(material(PKI.service("issuer-authorizer"))))
                    .addService(ISSUER).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", () -> "qr_app");
        r.add("spring.datasource.password", () -> "qr_app_test");
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.flyway.user", PG::getUsername);
        r.add("spring.flyway.password", PG::getPassword);
        r.add("qr.issuer-target", () -> "localhost:" + GRPC.getPort());
        PKI.service("qr-service").springProperties().forEach((k, v) -> r.add(k, () -> v));
        r.add("qr.token-key-base64", () -> Base64.getEncoder().encodeToString(new byte[32]));
        // Sin Kafka en este test: el tablero de terminales arranca vacio y el test lo maneja a mano (ADR 0030).
        r.add("qr.terminal-status-enabled", () -> "false");
        r.add("switch.kafka.password", () -> "sin-kafka-en-este-test");
        TOKENS.springProperties().forEach((k, v) -> r.add(k, () -> v));
        TlsContainers.valkeySpringProperties(VALKEY, VALKEY_PASSWORD).forEach((k, v) -> r.add(k, () -> v));
    }

    @AfterAll
    static void stopGrpc() {
        GRPC.shutdownNow();
        TOKENS.close();
        VALKEY.stop();
    }

    @LocalServerPort
    int port;
    @Autowired
    QrService qrService;

    RestClient wallet;
    RestClient atm1;
    RestClient atm2;
    RestClient recon;
    RestClient gateway;
    JdbcClient owner;

    static TlsMaterial material(TestPki.Material m) {
        return TlsMaterial.load(m.cert(), m.key(), m.ca(), m.terminalCa());
    }

    /** Cliente HTTPS con la identidad dada; {@code null} = sin certificado (la wallet: su identidad es el token). */
    RestClient client(TestPki.Material who) throws Exception {
        SSLContext ctx = who == null ? SSLContext.getInstance(TlsMaterial.PROTOCOL) : material(who)
                .sslContext(TlsMaterial.Trust.SERVICES);
        if (who == null) {
            ctx.init(null, material(PKI.service("probe")).trustManagers(TlsMaterial.Trust.SERVICES), null);
        }
        HttpClient hc = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(ctx).build();
        return RestClient.builder().baseUrl("https://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory(hc))
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {
                    throw new HttpError(res.getStatusCode().value());
                }).build();
    }

    @BeforeEach
    void setUp() throws Exception {
        wallet = client(null);
        atm1 = client(PKI.terminal("ATM00001"));
        atm2 = client(PKI.terminal("ATM00002"));
        recon = client(PKI.service("clearing-recon"));
        gateway = client(PKI.service("acquirer-gateway"));
        owner = JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(PG.getJdbcUrl(),
                PG.getUsername(), PG.getPassword()));
        owner.sql("INSERT INTO wallet_card (wallet_id, pan_token) VALUES ('W-IT', '4111110000001112') "
                + "ON CONFLICT DO NOTHING").update();
        ISSUER.reset();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> post(RestClient as, String path, Object body) {
        return as.post().uri(path).body(body).retrieve().body(Map.class);
    }

    String url(String path) {
        return "https://localhost:" + port + path;
    }

    /** Pedido de la wallet como lo hace la app: token DPoP + proof nuevo para este metodo y esta URL. */
    @SuppressWarnings("unchecked")
    Map<String, Object> walletPost(WalletTokens.Wallet w, String path, Object body) {
        return wallet.post().uri(path).headers(h -> w.headers("POST", url(path)).forEach(h::set)).body(body)
                .retrieve().body(Map.class);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> walletGet(WalletTokens.Wallet w, String path) {
        return wallet.get().uri(path).headers(h -> w.headers("GET", url(path)).forEach(h::set)).retrieve()
                .body(Map.class);
    }

    /** Respuesta completa (estado y headers) sin lanzar: para los 401/403/429. */
    org.springframework.http.ResponseEntity<String> raw(String method, String path, Map<String, String> headers) {
        RestClient.RequestBodySpec spec = wallet.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path)
                .headers(h -> headers.forEach(h::set));
        if (method.equals("POST")) {
            spec.contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(Map.of("amountMinor", 1_000, "currency", "032"));
        }
        return spec.exchange((req, res) -> org.springframework.http.ResponseEntity.status(res.getStatusCode())
                .headers(res.getHeaders()).body(new String(res.getBody().readAllBytes())));
    }

    long sessionsOf(String walletId) {
        return owner.sql("SELECT count(*) FROM qr_session WHERE wallet_id = :w").param("w", walletId)
                .query(Long.class).single();
    }

    @Test
    void extraccionDePuntaAPuntaPorHttpConHistorialEnPostgres() {
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        var created = walletPost(w, "/v1/wallets/W-IT/qr/withdrawals",
                Map.of("amountMinor", 15_000, "currency", "032"));
        String id = (String) created.get("sessionId");
        var scan = post(atm1, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.get("qr")));
        assertThat(scan.get("state")).isEqualTo("AUTHORIZED");
        assertThat(ISSUER.authorizations).singleElement()
                .satisfies(r -> assertThat(r.cardAcceptorId()).isEqualTo("ATM00001"));
        var done = post(atm1, "/v1/terminals/ATM00001/qr/sessions/" + id + "/dispense",
                Map.of("dispensed", true));
        assertThat(done.get("state")).isEqualTo("DISPENSED");
        assertThat(owner.sql("SELECT event FROM qr_session_event WHERE session_id = :id ORDER BY seq")
                .param("id", UUID.fromString(id)).query(String.class).list())
                .containsExactly("SCAN", "APPROVE", "DISPENSED");
        // reusar el QR: 409; QR basura: 422; sesion de otra wallet (con un token de esa otra wallet): 404
        assertThatThrownBy(() -> post(atm2, "/v1/terminals/ATM00002/qr/scan", Map.of("qr", created.get("qr"))))
                .isEqualTo(new HttpError(409));
        assertThatThrownBy(() -> post(atm2, "/v1/terminals/ATM00002/qr/scan", Map.of("qr", "000201")))
                .isEqualTo(new HttpError(422));
        assertThatThrownBy(() -> walletGet(TOKENS.wallet("W-OTRA"), "/v1/wallets/W-OTRA/qr/sessions/" + id))
                .isEqualTo(new HttpError(404));
        assertThat(walletGet(w, "/v1/wallets/W-IT/qr/sessions/" + id).get("state")).isEqualTo("DISPENSED");
    }

    @Test
    void escaneosConcurrentesEnPostgresConsumenElTokenUnaSolaVez() throws Exception {
        var created = qrService.createWithdrawal("W-IT", 5_000, "032");
        List<Boolean> wins = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> fs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String terminal = "ATM0000" + i;
                fs.add(pool.submit(() -> {
                    start.await();
                    try {
                        qrService.scan(terminal, created.qr());
                        return true;
                    } catch (QrService.ConflictException e) {
                        return false;
                    }
                }));
            }
            start.countDown();
            for (Future<Boolean> f : fs) {
                wins.add(f.get());
            }
        }
        assertThat(wins).containsOnlyOnce(true);
        assertThat(ISSUER.authorizations).hasSize(1);
    }

    @Test
    void depositoVerificadoPorLaConciliacionSeAcreditaUnaVezYSoloConElLlamadorPermitido() {
        var created = qrService.createDeposit("W-IT", 30_000, "032");
        qrService.scan("ATM00001", created.qr());
        post(atm1, "/v1/terminals/ATM00001/qr/sessions/" + created.sessionId() + "/count",
                Map.of("countedMinor", 30_000));
        String path = "/internal/v1/qr/sessions/" + created.sessionId() + "/reconciliation";
        Map<String, Object> body = Map.of("outcome", "VERIFIED", "verifiedMinor", 30_000);
        assertThatThrownBy(() -> post(gateway, path, body)).isEqualTo(new HttpError(403));
        assertThatThrownBy(() -> post(atm1, path, body)).isEqualTo(new HttpError(403));
        assertThat(post(recon, path, body).get("state")).isEqualTo("CREDITED");
        assertThat(post(recon, path, body).get("state")).isEqualTo("CREDITED");
        assertThat(qrService.relay(10)).isEqualTo(1);
        assertThat(qrService.relay(10)).isZero();
        assertThat(ISSUER.credits).singleElement().satisfies(c -> {
            assertThat(c.isCredit()).isTrue();
            assertThat(c.amount().minorUnits()).isEqualTo(30_000);
        });
    }

    @Test
    void unaTerminalSoloOperaEnSuNombreYLaApiInternaEsSoloDeLaConciliacion() {
        var created = qrService.createWithdrawal("W-IT", 3_000, "032");
        // ATM00001 con su certificado intentando escanear como ATM00002: 403 y el token sigue sin consumir.
        assertThatThrownBy(() -> post(atm1, "/v1/terminals/ATM00002/qr/scan", Map.of("qr", created.qr())))
                .isEqualTo(new HttpError(403));
        assertThat(ISSUER.authorizations).isEmpty();
        // W12: la wallet (sin certificado), aun con un token valido, no llega a la API de terminales ni a la interna.
        assertThatThrownBy(() -> post(wallet, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.qr())))
                .isEqualTo(new HttpError(403));
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        assertThat(raw("POST", "/v1/terminals/ATM00001/qr/scan",
                w.headers("POST", url("/v1/terminals/ATM00001/qr/scan"))).getStatusCode().value()).isEqualTo(403);
        assertThatThrownBy(() -> post(atm1, "/internal/v1/qr/relay", Map.of())).isEqualTo(new HttpError(403));
        assertThatThrownBy(() -> wallet.get().uri("/internal/v1/qr/sessions/open").retrieve().body(String.class))
                .isEqualTo(new HttpError(403));
        assertThat(recon.get().uri("/internal/v1/qr/sessions/open").retrieve().body(String.class)).isNotNull();
        // Y la terminal legitima si puede.
        assertThat(post(atm1, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.qr())).get("state"))
                .isEqualTo("AUTHORIZED");
    }

    @Autowired
    dev.miniswitch.terminal.TerminalStatusBoard terminals;

    @org.springframework.boot.test.web.server.LocalManagementPort
    int managementPort;

    /** ADR 0028: el OpenAPI (para ZAP) esta en el puerto de management y nunca en el de negocio. */
    @Test
    void elOpenApiSePublicaSoloEnElPuertoDeManagement() {
        String spec = RestClient.create("http://localhost:" + managementPort).get()
                .uri("/actuator/openapi").retrieve().body(String.class);
        assertThat(spec).contains("\"openapi\"", "/v1/terminals/{terminalId}/qr/scan", "/v1/wallets/{walletId}/qr/withdrawals",
                "/internal/v1/qr/relay");
        assertThatThrownBy(() -> wallet.get().uri("/v3/api-docs").retrieve().body(String.class))
                .isEqualTo(new HttpError(404));
    }

    /** T7 (spec terminal comprometida): una terminal en cuarentena no opera por QR (403 sin efecto) hasta el release. */
    @Test
    void unaTerminalEnCuarentenaNoOperaPorQrHastaQueOperacionesLaLibera() {
        var created = qrService.createWithdrawal("W-IT", 4_000, "032");
        terminals.apply(new dev.miniswitch.terminal.TerminalStatusEvent("ATM00001",
                dev.miniswitch.common.terminal.TerminalStatus.QUARANTINED, java.util.List.of("D2"),
                java.time.Instant.now(), "acquirer-gateway"));
        try {
            assertThatThrownBy(() -> post(atm1, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.qr())))
                    .isEqualTo(new HttpError(403));
            assertThat(ISSUER.authorizations).as("teorema 9b: nada llego al emisor").isEmpty();
        } finally {
            terminals.apply(new dev.miniswitch.terminal.TerminalStatusEvent("ATM00001",
                    dev.miniswitch.common.terminal.TerminalStatus.ACTIVE, java.util.List.of(), java.time.Instant.now(),
                    "ops"));
        }
        assertThat(post(atm1, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.qr())).get("state"))
                .as("el token no se consumio mientras estaba en cuarentena").isEqualTo("AUTHORIZED");
    }

    @Test
    void laBaseImpideCambiarUnEstadoFinalLosDatosAtadosAlTokenYBorrarHistorial() {
        var created = qrService.createWithdrawal("W-IT", 1_000, "032");
        var id = created.sessionId();
        JdbcClient app = JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                PG.getJdbcUrl(), "qr_app", "qr_app_test"));
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET amount_minor = 999999 WHERE id = :id")
                .param("id", id).update()).rootCause().hasMessageContaining("atados al token");
        app.sql("UPDATE qr_session SET state = 'EXPIRED' WHERE id = :id").param("id", id).update();
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET state = 'SCANNED' WHERE id = :id")
                .param("id", id).update()).rootCause().hasMessageContaining("estado final");
        assertThatThrownBy(() -> app.sql("DELETE FROM qr_session WHERE id = :id").param("id", id).update())
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.sql("INSERT INTO wallet_card (wallet_id, pan_token) VALUES ('W-X', '1')")
                .update()).rootCause().hasMessageContaining("permission denied");
    }

    /** Spec qr-reverso-parcial P1, P2, P6 por HTTP con el certificado de la terminal; el campo 95 viaja por gRPC. */
    @Test
    void p1_dispensadoParcialPorHttpReversaLaDiferenciaConCampo95() {
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        var created = walletPost(w, "/v1/wallets/W-IT/qr/withdrawals",
                Map.of("amountMinor", 15_000, "currency", "032"));
        String id = (String) created.get("sessionId");
        post(atm1, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.get("qr")));
        String dispense = "/v1/terminals/ATM00001/qr/sessions/" + id + "/dispense";
        assertThatThrownBy(() -> post(atm1, dispense, Map.of("dispensed", true, "dispensedMinor", 15_001)))
                .isEqualTo(new HttpError(400));
        var done = post(atm1, dispense, Map.of("dispensed", true, "dispensedMinor", 5_000));
        assertThat(done.get("state")).isEqualTo("DISPENSED");
        assertThat(((Number) done.get("dispensedMinor")).longValue()).isEqualTo(5_000L);
        assertThat(post(atm1, dispense, Map.of("dispensed", true, "dispensedMinor", 5_000)).get("state"))
                .isEqualTo("DISPENSED");
        assertThatThrownBy(() -> post(atm1, dispense, Map.of("dispensed", true))).isEqualTo(new HttpError(409));
        assertThat(owner.sql("SELECT event FROM qr_session_event WHERE session_id = :id ORDER BY seq")
                .param("id", UUID.fromString(id)).query(String.class).list())
                .containsExactly("SCAN", "APPROVE", "PARTIALLY_DISPENSED");
        assertThat(((Number) walletGet(w, "/v1/wallets/W-IT/qr/sessions/" + id).get("dispensedMinor")).longValue())
                .isEqualTo(5_000L);
        assertThat(qrService.relay(10)).isEqualTo(1);
        assertThat(ISSUER.reversals).singleElement().satisfies(r -> {
            assertThat(r.isReversal()).isTrue();
            assertThat(r.replacementAmountMinor()).isEqualTo(5_000L);
            assertThat(r.amount().minorUnits()).isEqualTo(15_000L);
        });
    }

    /** P11: la base no acepta un importe dispensado fuera de rango, en otro estado, ni que cambie una vez fijado. */
    @Test
    void p11_laBaseAtaElImporteDispensado() {
        var created = qrService.createWithdrawal("W-IT", 1_000, "032");
        var id = created.sessionId();
        JdbcClient app = JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                PG.getJdbcUrl(), "qr_app", "qr_app_test"));
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET dispensed_minor = 500 WHERE id = :id")
                .param("id", id).update()).rootCause().hasMessageContaining("qr_session_dispensed_minor");
        qrService.scan("ATM00001", created.qr());
        qrService.dispense("ATM00001", id, true, 400L);
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET dispensed_minor = 600 WHERE id = :id")
                .param("id", id).update()).rootCause().hasMessageContaining("importe dispensado");
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET dispensed_minor = NULL WHERE id = :id")
                .param("id", id).update()).rootCause().hasMessageContaining("importe dispensado");
        var full = qrService.createWithdrawal("W-IT", 1_000, "032");
        qrService.scan("ATM00001", full.qr());
        qrService.dispense("ATM00001", full.sessionId(), true);
        assertThatThrownBy(() -> app.sql("UPDATE qr_session SET dispensed_minor = 1000 WHERE id = :id")
                .param("id", full.sessionId()).update()).rootCause().hasMessageContaining("qr_session_dispensed_minor");
    }

    @Test
    void sinRespuestaDelEmisorLaSesionSeReversaYElReversoSeEntrega() {
        ISSUER.failAuthorize = true;
        var created = qrService.createWithdrawal("W-IT", 2_000, "032");
        var scan = qrService.scan("ATM00001", created.qr());
        assertThat(scan.responseCode()).isEqualTo("91");
        ISSUER.failAuthorize = false;
        assertThat(qrService.relay(10)).isEqualTo(1);
        assertThat(ISSUER.reversals).singleElement()
                .satisfies(r -> assertThat(r.isReversal()).isTrue());
    }

    // ------------------------------------------------------------------------- wallet (ADR 0019, ADR 0034)

    static final String CREATE = "/v1/wallets/W-IT/qr/withdrawals";

    int status(String method, String path, Map<String, String> headers) {
        return raw(method, path, headers).getStatusCode().value();
    }

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    /** W1 y W2: sin token, 401 que anuncia DPoP; un token valido presentado como Bearer tambien es 401. */
    @Test
    void w1_w2_sinTokenOConBearerNoSeOperaYSeAnunciaDpop() {
        long before = sessionsOf("W-IT");
        var none = raw("POST", CREATE, Map.of());
        assertThat(none.getStatusCode().value()).isEqualTo(401);
        assertThat(none.getHeaders().getFirst("WWW-Authenticate")).startsWith("DPoP");
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        assertThat(status("POST", CREATE, Map.of("Authorization", "Bearer " + w.accessToken()))).isEqualTo(401);
        assertThat(status("POST", CREATE, Map.of("Authorization", "Bearer " + w.accessToken(),
                "DPoP", WalletTokens.proof(w.dpopKey(), "POST", url(CREATE), w.accessToken())))).isEqualTo(401);
        assertThat(sessionsOf("W-IT")).isEqualTo(before);
    }

    /**
     * M6-aws A9: desde un proxy de confianza la IP del rate limiting es la del X-Forwarded-For y el htu del proof es
     * la URL publica (esquema y puerto del ALB); la URL interna ya no vale. A8 (sin proxy de confianza) en
     * TrustedProxyFilterTest.
     */
    @Test
    void m6_a9_detrasDelAlbValenLaIpDelClienteYElHtuPublico() {
        WalletTokens.Wallet w = TOKENS.wallet("W-IT", "user-alb", WalletTokens.ALL_SCOPES);
        String publica = "https://localhost" + CREATE;
        Map<String, String> alb = Map.of("X-Forwarded-For", "198.51.100.1, 203.0.113.77",
                "X-Forwarded-Proto", "https", "X-Forwarded-Port", "443");
        long before = sessionsOf("W-IT");

        var interna = new java.util.HashMap<>(alb);
        interna.putAll(w.headers("POST", url(CREATE)));
        assertThat(status("POST", CREATE, interna)).isEqualTo(401);

        var conPublica = new java.util.HashMap<>(alb);
        conPublica.putAll(w.headers("POST", publica));
        assertThat(status("POST", CREATE, conPublica)).isEqualTo(201);
        assertThat(sessionsOf("W-IT")).isEqualTo(before + 1);
        // el usuario ACL de qr-service solo tiene HMGET (no EXISTS): un bucket existe si tiene sus campos
        assertThat(bucket("rl:ip:203.0.113.77")).as("el bucket por IP es el del cliente").isTrue();
        assertThat(bucket("rl:ip:198.51.100.1")).as("lo que escribe el cliente a la izquierda no vale").isFalse();
    }

    boolean bucket(String key) {
        return redis.<String, String>opsForHash().multiGet(key, java.util.List.of("tokens", "ts")).stream()
                .anyMatch(java.util.Objects::nonNull);
    }

    /** W3, W4 y W6: proof de otra clave, de otro metodo o URL, sin ath; token vencido, ajeno o mal firmado. */
    @Test
    void w3_w4_w6_proofsYTokensInvalidosSon401SinEfecto() {
        long before = sessionsOf("W-IT");
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        String at = w.accessToken();
        String u = url(CREATE);
        ECKey other = WalletTokens.newKey();
        Map<String, Map<String, String>> casos = new java.util.LinkedHashMap<>();
        casos.put("W3 proof de otra clave", Map.of("Authorization", "DPoP " + at,
                "DPoP", WalletTokens.proof(other, "POST", u, at)));
        casos.put("W4 otro metodo", Map.of("Authorization", "DPoP " + at,
                "DPoP", WalletTokens.proof(w.dpopKey(), "GET", u, at)));
        casos.put("W4 otra URL", Map.of("Authorization", "DPoP " + at,
                "DPoP", WalletTokens.proof(w.dpopKey(), "POST", url("/v1/wallets/W-IT/qr/deposits"), at)));
        casos.put("W4 sin ath", Map.of("Authorization", "DPoP " + at,
                "DPoP", WalletTokens.proof(w.dpopKey(), "POST", u, null)));
        casos.put("W4 proof viejo", Map.of("Authorization", "DPoP " + at, "DPoP", WalletTokens.proof(w.dpopKey(),
                "POST", u, at, UUID.randomUUID().toString(), java.time.Instant.now().minusSeconds(600))));
        String thumb = thumbprint(w.dpopKey());
        java.util.function.Function<String, Map<String, String>> with = token -> Map.of("Authorization",
                "DPoP " + token, "DPoP", WalletTokens.proof(w.dpopKey(), "POST", u, token));
        casos.put("W6 vencido", with.apply(TOKENS.token(c -> base(c, thumb).expirationTime(
                java.util.Date.from(java.time.Instant.now().minusSeconds(120))), TOKENS.realmKey())));
        casos.put("W6 otro iss", with.apply(TOKENS.token(c -> base(c, thumb).issuer("https://otro/realms/x"),
                TOKENS.realmKey())));
        casos.put("W6 otra audiencia", with.apply(TOKENS.token(c -> base(c, thumb).audience("otro-servicio"),
                TOKENS.realmKey())));
        casos.put("W6 firmado con otra clave", with.apply(TOKENS.token(c -> base(c, thumb), other)));
        casos.put("W6 sin cnf (no ligado)", with.apply(TOKENS.token(c -> base(c, thumb).claim("cnf", null),
                TOKENS.realmKey())));
        casos.forEach((caso, headers) -> assertThat(status("POST", CREATE, headers)).as(caso).isEqualTo(401));
        assertThat(sessionsOf("W-IT")).isEqualTo(before);
    }

    static com.nimbusds.jwt.JWTClaimsSet.Builder base(com.nimbusds.jwt.JWTClaimsSet.Builder c, String jkt) {
        return c.subject("user-W-IT").claim("wallet_id", "W-IT").claim("scope", "qr:withdraw qr:read")
                .claim("cnf", Map.of("jkt", jkt));
    }

    static String thumbprint(ECKey k) {
        try {
            return k.computeThumbprint().toString();
        } catch (com.nimbusds.jose.JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** W5: el mismo proof dos veces no; y un jti que ya vio otra instancia (esta en Valkey) tampoco. */
    @Test
    void w5_unProofNoSeReusaNiEnOtraInstancia() {
        WalletTokens.Wallet w = TOKENS.wallet("W-IT");
        String path = "/v1/wallets/W-IT/qr/sessions/" + UUID.randomUUID();
        Map<String, String> once = w.headers("GET", url(path));
        assertThat(status("GET", path, once)).isEqualTo(404);   // autenticado: la sesion no existe
        assertThat(status("GET", path, once)).isEqualTo(401);   // el mismo proof otra vez
        String jti = UUID.randomUUID().toString();
        redis.opsForValue().set("dpop:" + jti, "1", Duration.ofMinutes(2));   // lo vio otra instancia
        assertThat(status("GET", path, Map.of("Authorization", "DPoP " + w.accessToken(), "DPoP",
                WalletTokens.proof(w.dpopKey(), "GET", url(path), w.accessToken(), jti, java.time.Instant.now()))))
                .isEqualTo(401);
    }

    /** W7 y W8: token de otra wallet o sin el scope de la operacion: 403 sin efecto. */
    @Test
    void w7_w8_otraWalletOSinScopeEs403SinEfecto() {
        long before = sessionsOf("W-IT");
        assertThat(status("POST", CREATE, TOKENS.wallet("W-OTRA").headers("POST", url(CREATE)))).isEqualTo(403);
        assertThat(status("POST", CREATE, TOKENS.wallet("W-IT", "qr:read", "qr:deposit")
                .headers("POST", url(CREATE)))).isEqualTo(403);
        String read = "/v1/wallets/W-IT/qr/sessions/" + UUID.randomUUID();
        assertThat(status("GET", read, TOKENS.wallet("W-IT", "qr:withdraw").headers("GET", url(read))))
                .isEqualTo(403);
        assertThat(sessionsOf("W-IT")).isEqualTo(before);
    }

    /** W9: por usuario (3 creaciones/min en este test): la cuarta es 429 con Retry-After y no crea sesion. */
    @Test
    void w9_limitePorUsuarioDevuelve429ConRetryAfterSinCrearSesion() {
        WalletTokens.Wallet w = TOKENS.wallet("W-IT", "user-limite", WalletTokens.ALL_SCOPES);
        long before = sessionsOf("W-IT");
        for (int i = 0; i < 3; i++) {
            assertThat(status("POST", CREATE, w.headers("POST", url(CREATE)))).isEqualTo(201);
        }
        var limited = raw("POST", CREATE, w.headers("POST", url(CREATE)));
        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(Integer.parseInt(limited.getHeaders().getFirst("Retry-After"))).isBetween(1, 60);
        assertThat(limited.getBody()).isEqualTo("{\"error\":\"rate_limited\"}");
        assertThat(sessionsOf("W-IT")).isEqualTo(before + 3);
        // las consultas tienen su propio bucket
        String read = "/v1/wallets/W-IT/qr/sessions/" + UUID.randomUUID();
        assertThat(status("GET", read, w.headers("GET", url(read)))).isEqualTo(404);
    }

    /**
     * W11: con Valkey sin responder los limites siguen (por instancia) y la metrica lo muestra. Casi al final: despues
     * de una falla, qr-service no vuelve a probar Valkey por unos segundos (lo asumen los tests de Valkey compartido).
     */
    @Test
    @Order(Integer.MAX_VALUE - 1)
    void w11_conValkeyCaidoLosLimitesSiguenPorInstancia() {
        var docker = VALKEY.getDockerClient();
        docker.pauseContainerCmd(VALKEY.getContainerId()).exec();
        try {
            WalletTokens.Wallet w = TOKENS.wallet("W-IT", "user-sin-valkey", WalletTokens.ALL_SCOPES);
            for (int i = 0; i < 3; i++) {
                assertThat(status("POST", CREATE, w.headers("POST", url(CREATE)))).isEqualTo(201);
            }
            assertThat(status("POST", CREATE, w.headers("POST", url(CREATE)))).isEqualTo(429);
            assertThat(meters.get("switch.qr.rate_limit.backend").gauge().value()).isZero();
        } finally {
            docker.unpauseContainerCmd(VALKEY.getContainerId()).exec();
        }
    }

    /** W10: por IP antes de mirar el token. Ultimo: agota el bucket de 127.0.0.1 para el resto de la corrida. */
    @Test
    @Order(Integer.MAX_VALUE)
    void w10_limitePorIpAntesDeValidarElToken() {
        int limited = 0;
        for (int i = 1; i <= 300 && limited == 0; i++) {   // 200 de capacidad + lo que recarga mientras corre
            int code = status("POST", CREATE, Map.of("Authorization", "DPoP basura"));
            if (code == 429) {
                limited = i;
            } else {
                assertThat(code).isEqualTo(401);
            }
        }
        assertThat(limited).as("el bucket por IP (200) se agota antes de 300 pedidos").isPositive();
        assertThat(meters.get("switch.qr.rate_limited").tag("scope", "ip").counter().count()).isPositive();
    }

    /** Error HTTP comparable por codigo (para las aserciones). */
    static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof HttpError h && h.status == status;
        }

        @Override
        public int hashCode() {
            return status;
        }
    }

    /** Emisor gRPC falso: aprueba todo (o falla con UNAVAILABLE) y registra lo que recibe. */
    static final class FakeIssuer extends IssuerAuthorizationGrpc.IssuerAuthorizationImplBase {
        final List<AuthorizationRequest> authorizations = new CopyOnWriteArrayList<>();
        final List<AuthorizationRequest> reversals = new CopyOnWriteArrayList<>();
        final List<AuthorizationRequest> credits = new CopyOnWriteArrayList<>();
        volatile boolean failAuthorize;

        void reset() {
            authorizations.clear();
            reversals.clear();
            credits.clear();
            failAuthorize = false;
        }

        private static void ok(AuthorizationRequest r, String id, StreamObserver<AuthorizeResponse> out) {
            out.onNext(AuthorizationMessages.toProto(
                    new AuthorizationResponse(ResponseCode.APPROVED, id, r.rrn(), r.stan(), 1L, false)));
            out.onCompleted();
        }

        @Override
        public void authorize(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
            if (failAuthorize) {
                out.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            AuthorizationRequest r = AuthorizationMessages.fromProto(request);
            authorizations.add(r);
            ok(r, "AUTHIT", out);
        }

        @Override
        public void reverse(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
            AuthorizationRequest r = AuthorizationMessages.fromProto(request);
            reversals.add(r);
            ok(r, "000000", out);
        }

        @Override
        public void credit(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
            AuthorizationRequest r = AuthorizationMessages.fromProto(request);
            credits.add(r);
            ok(r, "CREDIT", out);
        }
    }
}

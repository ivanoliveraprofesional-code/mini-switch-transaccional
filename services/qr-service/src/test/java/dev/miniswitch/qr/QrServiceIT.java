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
        "qr.expire-every=1h", "qr.relay-every=1h", "management.server.port=0"})
class QrServiceIT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("qr").withInitScript("qr-roles.sql")
            .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));

    /** PKI efimera: todo el trafico de este test va por mTLS real (ADR 0018). */
    static final TestPki PKI;
    static final FakeIssuer ISSUER = new FakeIssuer();
    static final Server GRPC;

    static {
        try {
            PKI = TestPki.create(Files.createTempDirectory("qr-it-pki"));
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
    }

    @AfterAll
    static void stopGrpc() {
        GRPC.shutdownNow();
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

    /** Cliente HTTPS con la identidad dada; {@code null} = sin certificado (la wallet: OAuth pendiente). */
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

    @Test
    void extraccionDePuntaAPuntaPorHttpConHistorialEnPostgres() {
        var created = post(wallet, "/v1/wallets/W-IT/qr/withdrawals",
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
        // reusar el QR: 409; QR basura: 422; wallet ajena: 404
        assertThatThrownBy(() -> post(atm2, "/v1/terminals/ATM00002/qr/scan", Map.of("qr", created.get("qr"))))
                .isEqualTo(new HttpError(409));
        assertThatThrownBy(() -> post(atm2, "/v1/terminals/ATM00002/qr/scan", Map.of("qr", "000201")))
                .isEqualTo(new HttpError(422));
        assertThatThrownBy(() -> wallet.get().uri("/v1/wallets/W-OTRA/qr/sessions/" + id).retrieve().body(Map.class))
                .isEqualTo(new HttpError(404));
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
        // La wallet (sin certificado) no llega a la API de terminales ni a la interna.
        assertThatThrownBy(() -> post(wallet, "/v1/terminals/ATM00001/qr/scan", Map.of("qr", created.qr())))
                .isEqualTo(new HttpError(403));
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

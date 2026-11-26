package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.CaptureRequest;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.issuer.config.IssuerProperties;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.InMemoryIssuerStore;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.grpc.GrpcTls;
import dev.miniswitch.tls.spring.SwitchTls;
import dev.miniswitch.tls.testing.TestPki;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** El emisor solo atiende por mTLS y a quien la allowlist permite, RPC por RPC (ADR 0018). */
class IssuerGrpcMtlsTest {

    @TempDir
    Path dir;
    TestPki pki;
    GrpcServerLifecycle server;
    int port;
    SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void start() throws Exception {
        pki = TestPki.create(dir);
        TestPki.Material own = pki.service("issuer-authorizer");
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
        InMemoryIssuerStore store = new InMemoryIssuerStore();
        store.addCard(IssuerGrpcServiceTest.TOKEN, "ACC-1", 50_000);
        new FundingService(store, store, clock).fund("ACC-1", 30_000, "alta");
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        server = new GrpcServerLifecycle(new IssuerProperties("America/Argentina/Buenos_Aires", port,
                new IssuerProperties.Outbox(false, 500, 100)), new AuthorizationEngine(store, store, clock),
                SwitchTelemetry.noop(), meters,
                new StaticListableBeanFactory().getBeanProvider(ObservationRegistry.class),
                new StaticListableBeanFactory().getBeanProvider(dev.miniswitch.issuer.domain.ClearingService.class),
                SwitchTls.enabled(TlsMaterial.load(own.cert(), own.key(), own.ca(), own.terminalCa()),
                        "issuer-authorizer"));
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    Status.Code as(TestPki.Material who, Function<IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub, ?> rpc) {
        TlsMaterial m = TlsMaterial.load(who.cert(), who.key(), who.ca(), who.terminalCa());
        ManagedChannel ch = NettyChannelBuilder.forAddress("localhost", port).sslContext(GrpcTls.client(m)).build();
        try {
            rpc.apply(IssuerAuthorizationGrpc.newBlockingStub(ch).withDeadlineAfter(10, TimeUnit.SECONDS));
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        } finally {
            ch.shutdownNow();
        }
    }

    static Function<IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub, ?> authorize(String stan) {
        return s -> s.authorize(AuthorizationMessages.toProto(IssuerGrpcServiceTest.withdrawal(stan, 1_000)));
    }

    static final Function<IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub, ?> CAPTURE =
            s -> s.capture(CaptureRequest.newBuilder().setBusinessDate("2026-11-25").build());

    @Test
    void elRouterYQrServiceAutorizanPorMtls() {
        assertThat(as(pki.service("switch-router"), authorize("000001"))).isEqualTo(Status.Code.OK);
        assertThat(as(pki.service("qr-service"), authorize("000002"))).isEqualTo(Status.Code.OK);
        assertThat(meters.find("switch.issuer.grpc.access").tags("identity", "svc/switch-router", "outcome", "allowed")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void elGatewayNoPuedeHablarConElEmisorAunqueTengaUnCertificadoValido() {
        // Arquitectura §7.6: "router -> issuer si; gateway -> issuer no".
        assertThat(as(pki.service("acquirer-gateway"), authorize("000003"))).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(meters.find("switch.issuer.grpc.access").tags("identity", "rejected", "outcome", "denied")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void cadaRpcTieneSuPropiaAllowlist() {
        // Capture sin ClearingService responde UNIMPLEMENTED: paso la allowlist. El router no puede capturar.
        assertThat(as(pki.service("clearing-recon"), CAPTURE)).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(as(pki.service("switch-router"), CAPTURE)).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(as(pki.service("clearing-recon"), authorize("000004"))).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    void sinCertificadoValidoNoHayHandshake() {
        assertThat(as(pki.terminal("ATM00001"), authorize("000005"))).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(as(pki.serviceSignedByTerminalCa("switch-router"), authorize("000006")))
                .isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(as(pki.expiredService("switch-router"), authorize("000007"))).isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    void elTextoPlanoNoEsAtendido() {
        ManagedChannel ch = NettyChannelBuilder.forAddress("localhost", port).usePlaintext().build();
        try {
            IssuerAuthorizationGrpc.newBlockingStub(ch).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .authorize(AuthorizationMessages.toProto(IssuerGrpcServiceTest.withdrawal("000008", 1_000)));
            throw new AssertionError("el emisor atendio en texto plano");
        } catch (StatusRuntimeException e) {
            assertThat(e.getStatus().getCode()).isIn(Status.Code.UNAVAILABLE, Status.Code.INTERNAL,
                    Status.Code.UNKNOWN, Status.Code.DEADLINE_EXCEEDED);
        } finally {
            ch.shutdownNow();
        }
    }
}

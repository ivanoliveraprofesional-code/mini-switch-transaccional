package dev.miniswitch.router.adapter;

import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.router.routing.RouterService;
import dev.miniswitch.router.routing.RoutingTable;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcRoutingTest {

    volatile long delayMillis;
    volatile Status failWith;
    Server server;
    GrpcIssuerGateway gateway;
    RouterService router;

    @BeforeEach
    void start() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(new IssuerAuthorizationGrpc.IssuerAuthorizationImplBase() {
                    @Override
                    public void authorize(AuthorizeRequest req, StreamObserver<AuthorizeResponse> out) {
                        if (failWith != null) {
                            out.onError(failWith.asRuntimeException());
                            return;
                        }
                        sleep(delayMillis);
                        out.onNext(AuthorizeResponse.newBuilder().setResponseCode("00").setAuthorizationId("ZZZ999")
                                .setRrn(req.getRrn()).setStan(req.getStan()).setAvailableBalance(500).build());
                        out.onCompleted();
                    }
                }).build().start();
        gateway = new GrpcIssuerGateway(Map.of("issuer-a", InProcessChannelBuilder.forName(name).build()));
        router = new RouterService(() -> new RoutingTable("t1", List.of(new RoutingTable.Route("411111", "issuer-a"),
                new RoutingTable.Route("499999", "issuer-sin-canal"))), gateway, Duration.ofMillis(300));
    }

    @AfterEach
    void stop() {
        gateway.close();
        server.shutdownNow();
    }

    static AuthorizationRequest req(String token) {
        return new AuthorizationRequest("0200", "011000", new PanToken(token), Money.of(100, "032"), "1125134900",
                "000001", "104900", "1125", "533010000001", "ATM00001", null, null);
    }

    @Test
    void ruteaAlEmisorPorBin() {
        AuthorizationResponse r = router.route(req("4111110000001112"));
        assertThat(r.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(r.authorizationId()).isEqualTo("ZZZ999");
        assertThat(r.availableBalance()).isEqualTo(500);
    }

    @Test
    void binSinRutaEs92() {
        assertThat(router.route(req("5500000000000005")).responseCode()).isEqualTo(ResponseCode.UNABLE_TO_ROUTE);
    }

    @Test
    void emisorLentoEs91DentroDelDeadline() {
        delayMillis = 2_000;
        long t0 = System.nanoTime();
        assertThat(router.route(req("4111110000001112")).responseCode()).isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1_500));
    }

    @Test
    void emisorCaidoOSinCanalEs91() {
        failWith = Status.UNAVAILABLE;
        assertThat(router.route(req("4111110000001112")).responseCode()).isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(router.route(req(nonLuhnToken("499999000000111"))).responseCode()).isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
    }

    @Test
    void emisorRechazaFormatoEs30() {
        failWith = Status.INVALID_ARGUMENT;
        assertThat(router.route(req("4111110000001112")).responseCode()).isEqualTo(ResponseCode.FORMAT_ERROR);
    }

    static String nonLuhnToken(String body15) {
        char check = dev.miniswitch.common.pan.Luhn.checkDigit(body15);
        return body15 + (char) ('0' + (check - '0' + 1) % 10);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
